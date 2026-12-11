package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.Mock;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.checkout.Session;
import com.stripe.service.CheckoutService;
import com.stripe.service.V1Services;
import com.stripe.service.checkout.SessionService;

import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderRequest;

@ExtendWith(MockitoExtension.class)
class StripeCancelGatewayTest {
    private static final String CHECKOUT_ID = "cs_test_cancellation";
    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private CheckoutService checkoutService;
    @Mock
    private SessionService sessionService;
    private StripeCancelGateway stripeCancelGateway;
    private CancelProviderRequest cancelRequest;

    @BeforeEach
    void setUp() {
        stripeCancelGateway = new StripeCancelGateway(stripeClient);
        cancelRequest = new CancelProviderRequest(UUID.randomUUID(), CHECKOUT_ID);
    }

    @Test
    void provider_WhenCalled_ShouldReturnStripe() {
        var provider = stripeCancelGateway.provider();

        assertThat(provider).isEqualTo(PaymentProvider.STRIPE);
        verifyNoInteractions(stripeClient);
    }

    @Test
    void cancelRequest_WhenSessionIsOpenAndUnpaid_ShouldRetrieveThenExpire() throws Exception {
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenReturn(createCheckoutSession("expired", "unpaid"));

        stripeCancelGateway.cancelRequest(cancelRequest);

        var cancellationOperations = inOrder(sessionService);
        cancellationOperations.verify(sessionService).retrieve(CHECKOUT_ID);
        cancellationOperations.verify(sessionService).expire(CHECKOUT_ID);
        verifyNoMoreInteractions(sessionService);
    }

    @Test
    void cancelRequest_WhenSessionAlreadyExpired_ShouldNotExpireAgain() throws Exception {
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("expired", "unpaid"));

        stripeCancelGateway.cancelRequest(cancelRequest);

        verify(sessionService).retrieve(CHECKOUT_ID);
        verifyNoMoreInteractions(sessionService);
    }

    @ParameterizedTest
    @CsvSource({ "open,paid", "open,no_payment_required", "complete,paid", "complete,unpaid", "unknown,unpaid" })
    void cancelRequest_WhenSessionCannotBeExpired_ShouldRejectWithoutExpiration(String checkoutStatus, String paymentStatus)
            throws Exception {
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession(checkoutStatus, paymentStatus));

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        verify(sessionService, never()).expire(CHECKOUT_ID);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "cs_other", " " })
    void cancelRequest_WhenRetrievedSessionReferenceDiffers_ShouldRejectBeforeExpiration(String returnedCheckoutId)
            throws Exception {
        var retrievedSession = createCheckoutSession("open", "unpaid");
        retrievedSession.setId(returnedCheckoutId);
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(retrievedSession);

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider checkout ID does not match the requested session.");
        verify(sessionService, never()).expire(CHECKOUT_ID);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "cs_other", " " })
    void cancelRequest_WhenExpiredSessionReferenceDiffers_ShouldRejectConfirmation(String returnedCheckoutId)
            throws Exception {
        var expiredSession = createCheckoutSession("expired", "unpaid");
        expiredSession.setId(returnedCheckoutId);
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenReturn(expiredSession);

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider checkout ID does not match the requested session.");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "open", "complete", "unknown" })
    void cancelRequest_WhenExpirationStatusIsNotConfirmed_ShouldReject(String returnedStatus) throws Exception {
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenReturn(createCheckoutSession(returnedStatus, "unpaid"));

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Stripe checkout expiration could not be confirmed.");
    }

    @Test
    void cancelRequest_WhenLookupFails_ShouldPreserveCauseWithoutExpiration() throws Exception {
        var stripeFailure = new ApiConnectionException("Stripe lookup timed out.");
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenThrow(stripeFailure);

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.").hasCause(stripeFailure);
        verify(sessionService, never()).expire(CHECKOUT_ID);
    }

    @Test
    void cancelRequest_WhenExpirationFails_ShouldPreserveCause() throws Exception {
        var stripeFailure = new ApiConnectionException("Stripe expiration timed out.");
        mockStripeSessionService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenThrow(stripeFailure);

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.").hasCause(stripeFailure);
    }

    private void mockStripeSessionService() {
        when(stripeClient.v1()).thenReturn(stripeV1Services);
        when(stripeV1Services.checkout()).thenReturn(checkoutService);
        when(checkoutService.sessions()).thenReturn(sessionService);
    }

    private Session createCheckoutSession(String checkoutStatus, String paymentStatus) {
        var checkoutSession = new Session();
        checkoutSession.setId(CHECKOUT_ID);
        checkoutSession.setStatus(checkoutStatus);
        checkoutSession.setPaymentStatus(paymentStatus);
        return checkoutSession;
    }

}
