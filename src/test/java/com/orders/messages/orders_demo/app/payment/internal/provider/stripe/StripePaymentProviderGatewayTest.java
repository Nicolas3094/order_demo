package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderOutcome;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderResult;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.PaymentIntent;
import com.stripe.model.checkout.Session;
import com.stripe.service.CheckoutService;
import com.stripe.service.PaymentIntentService;
import com.stripe.service.V1Services;
import com.stripe.service.checkout.SessionService;

@ExtendWith(MockitoExtension.class)
class StripePaymentProviderGatewayTest {
    private static final String CHECKOUT_ID = "cs_test_lookup";
    private static final String PAYMENT_INTENT_ID = "pi_test_lookup";

    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private CheckoutService checkoutService;
    @Mock
    private SessionService sessionService;
    @Mock
    private PaymentIntentService paymentIntentService;

    @Mock
    private StripeAsyncPaymentFailureLookup asyncFailureLookup;

    private StripePaymentProviderGateway stripePaymentProviderGateway;
    private PaymentProviderLookup paymentLookup;

    @BeforeEach
    void setUp() {
        stripePaymentProviderGateway = new StripePaymentProviderGateway(stripeClient, new StripeAmountConverter(),
                asyncFailureLookup);
        paymentLookup = new PaymentProviderLookup(PaymentProvider.STRIPE, CHECKOUT_ID, null,
                new BigDecimal("246.00"), Currency.MXN);
    }

    @Test
    void lookupPayment_WhenCheckoutExpiredAndUnpaid_ShouldConfirmCancellation() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("expired", "unpaid"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.CANCELLED, null, null, null));
        verifyNoInteractions(paymentIntentService);
        verify(sessionService, never()).expire(CHECKOUT_ID);
    }

    @Test
    void lookupPayment_WhenCheckoutOpenAndUnpaid_ShouldKeepPaymentPending() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
        verifyNoInteractions(paymentIntentService);
        verify(sessionService, never()).expire(CHECKOUT_ID);
    }

    @Test
    void lookupPayment_WhenCompletedCheckoutHasMatchingSucceededIntent_ShouldConfirmSuccess() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(createPaymentIntent("succeeded"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult).isEqualTo(new PaymentProviderResult(
                PaymentProviderOutcome.SUCCEEDED, PAYMENT_INTENT_ID, null, null));
        verify(paymentIntentService).retrieve(PAYMENT_INTENT_ID);
        verifyNoInteractions(asyncFailureLookup);
    }

    @Test
    void lookupPayment_WhenCompletedCheckoutIsStillUnpaid_ShouldConsultPendingPaymentIntent() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "unpaid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(createPaymentIntent("processing"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
    }

    @ParameterizedTest
    @ValueSource(strings = { "processing", "requires_action", "requires_capture", "requires_confirmation",
            "requires_payment_method" })
    void lookupPayment_WhenIntentCanStillProgress_ShouldKeepReservation(String intentStatus) throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(createPaymentIntent(intentStatus));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
    }

    @ParameterizedTest
    @CsvSource({ "expired,paid", "expired,", "open,paid", "complete,no_payment_required", "unknown,unpaid", ",unpaid" })
    void lookupPayment_WhenSessionStateIsUnknownOrInconsistent_ShouldNotConfirmOutcome(String checkoutStatus,
            String paymentStatus) throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession(checkoutStatus, paymentStatus));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
        verifyNoInteractions(paymentIntentService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void lookupPayment_WhenCheckoutIdIsMissing_ShouldReturnUnknownWithoutCallingStripe(String checkoutId)
            throws Exception {
        paymentLookup = new PaymentProviderLookup(PaymentProvider.STRIPE, checkoutId, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.MXN);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "PAYPAL", "NONE" })
    void lookupPayment_WhenProviderIsUnsupported_ShouldRejectWithoutCallingStripe(PaymentProvider provider)
            throws Exception {
        paymentLookup = new PaymentProviderLookup(provider, CHECKOUT_ID, null, new BigDecimal("246.00"),
                Currency.MXN);

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment lookup is currently supported only for STRIPE.");
        verifyNoInteractions(stripeClient);
    }

    @Test
    void lookupPayment_WhenCheckoutIsMissing_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(null);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenStripeReturnsAnotherCheckout_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();

        var checkoutSession = createCheckoutSession("expired", "unpaid");
        checkoutSession.setId("cs_another_session");
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(checkoutSession);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
        verifyNoInteractions(paymentIntentService);
    }

    @Test
    void lookupPayment_WhenCompletedSessionHasNoIntent_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();

        var checkoutSession = createCheckoutSession("complete", "paid");
        checkoutSession.setPaymentIntent(null);
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(checkoutSession);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
        verifyNoInteractions(paymentIntentService);
    }

    @Test
    void lookupPayment_WhenKnownReferenceDoesNotMatchSessionIntent_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();

        paymentLookup = new PaymentProviderLookup(PaymentProvider.STRIPE, CHECKOUT_ID, "pi_another_payment",
                new BigDecimal("246.00"), Currency.MXN);
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
        verifyNoInteractions(paymentIntentService);
    }

    @Test
    void lookupPayment_WhenKnownReferenceMatches_ShouldConfirmSuccess() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        paymentLookup = new PaymentProviderLookup(PaymentProvider.STRIPE, CHECKOUT_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.MXN);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(createPaymentIntent("succeeded"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.providerRef()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.SUCCEEDED);
    }

    @Test
    void lookupPayment_WhenReceivedAmountDoesNotMatch_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("succeeded");
        paymentIntent.setAmount(24600L);
        paymentIntent.setAmountReceived(24500L);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenReceivedAmountIsMissing_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("succeeded");
        paymentIntent.setAmountReceived(null);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenCurrencyDoesNotMatch_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("succeeded");
        paymentIntent.setCurrency("usd");
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenCurrencyIsMissing_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("succeeded");
        paymentIntent.setCurrency(null);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenIntentIdDoesNotMatch_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("succeeded");
        paymentIntent.setId("pi_another_intent");
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenIntentIsMissing_ShouldReturnUnknown() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(null);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "canceled", "unknown" })
    void lookupPayment_WhenIntentStatusCannotConfirmOutcome_ShouldReturnUnknown(String intentStatus) throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(createPaymentIntent(intentStatus));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult)
                .isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.UNKNOWN, null, null, null));
    }

    @Test
    void lookupPayment_WhenCheckoutLookupFails_ShouldPreserveProviderCause() throws Exception {
        mockCheckoutService();

        var connectionFailure = new ApiConnectionException("Stripe is unavailable.");
        when(sessionService.retrieve(CHECKOUT_ID)).thenThrow(connectionFailure);

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot reconcile Stripe payment.")
                .hasCause(connectionFailure);
    }

    @Test
    void lookupPayment_WhenIntentLookupFails_ShouldPreserveProviderCause() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "paid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var connectionFailure = new ApiConnectionException("Stripe is unavailable.");
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenThrow(connectionFailure);

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot reconcile Stripe payment.")
                .hasCause(connectionFailure);
    }

    @Test
    void lookupPayment_WhenLookupIsNull_ShouldRejectBeforeCallingStripe() throws Exception {
        paymentLookup = null;

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(NullPointerException.class)
                .hasMessage("Payment lookup is required.");
        verifyNoInteractions(stripeClient);
    }

    @Test
    void lookupPayment_WhenDatabaseTransactionIsActive_ShouldRejectBeforeCallingStripe() {
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

            assertThat(lookupFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Payment provider lookup must run outside a database transaction.");
            verifyNoInteractions(stripeClient);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "requires_payment_method", "canceled" })
    void lookupPayment_WhenMatchingAsyncFailureIsConfirmed_ShouldReturnNormalizedFailure(String intentStatus)
            throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "unpaid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent(intentStatus);
        paymentIntent.setAmount(24600L);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);
        when(asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, PAYMENT_INTENT_ID)).thenReturn(true);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult).isEqualTo(new PaymentProviderResult(PaymentProviderOutcome.FAILED, null,
                402, "Stripe asynchronous payment failed."));
    }

    @Test
    void lookupPayment_WhenFailedIntentHasNoMatchingEvent_ShouldKeepReservation() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "unpaid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("requires_payment_method");
        paymentIntent.setAmount(24600L);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);
        when(asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, PAYMENT_INTENT_ID)).thenReturn(false);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
    }

    @Test
    void lookupPayment_WhenFailedIntentAmountDoesNotMatch_ShouldNotSearchOrConfirmFailure() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "unpaid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("requires_payment_method");
        paymentIntent.setAmount(24500L);
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
        verifyNoInteractions(asyncFailureLookup);
    }

    @Test
    void lookupPayment_WhenFailureEventLookupFails_ShouldPreserveCauseAndNotReturnFailure() throws Exception {
        mockCheckoutService();
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("complete", "unpaid"));
        when(stripeV1Services.paymentIntents()).thenReturn(paymentIntentService);
        var paymentIntent = createPaymentIntent("requires_payment_method");
        paymentIntent.setAmount(24600L);
        var connectionFailure = new ApiConnectionException("Event lookup failed.");
        when(paymentIntentService.retrieve(PAYMENT_INTENT_ID)).thenReturn(paymentIntent);
        when(asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, PAYMENT_INTENT_ID)).thenThrow(connectionFailure);

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class).hasCause(connectionFailure);
    }

    private void mockCheckoutService() {
        when(stripeClient.v1()).thenReturn(stripeV1Services);
        when(stripeV1Services.checkout()).thenReturn(checkoutService);
        when(checkoutService.sessions()).thenReturn(sessionService);
    }

    private Session createCheckoutSession(String checkoutStatus, String paymentStatus) {
        var checkoutSession = new Session();
        checkoutSession.setId(CHECKOUT_ID);
        checkoutSession.setStatus(checkoutStatus);
        checkoutSession.setPaymentStatus(paymentStatus);
        checkoutSession.setPaymentIntent(PAYMENT_INTENT_ID);
        return checkoutSession;
    }

    private PaymentIntent createPaymentIntent(String intentStatus) {
        var paymentIntent = new PaymentIntent();
        paymentIntent.setId(PAYMENT_INTENT_ID);
        paymentIntent.setStatus(intentStatus);
        paymentIntent.setAmountReceived(24600L);
        paymentIntent.setCurrency("mxn");
        return paymentIntent;
    }
}
