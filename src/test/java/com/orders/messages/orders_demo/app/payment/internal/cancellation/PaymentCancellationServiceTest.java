package com.orders.messages.orders_demo.app.payment.internal.cancellation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.checkout.Session;
import com.stripe.service.CheckoutService;
import com.stripe.service.V1Services;
import com.stripe.service.checkout.SessionService;

@ExtendWith(MockitoExtension.class)
class PaymentCancellationServiceTest {
    private static final String CHECKOUT_ID = "cs_test_cancellation";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/cancellation";

    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private CheckoutService checkoutService;
    @Mock
    private SessionService sessionService;
    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private PaymentAttemptTransitionService paymentAttemptTransitionService;

    @InjectMocks
    private PaymentCancellationService paymentCancellationService;

    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = { "CREATED", "PROCESSING" })
    void cancelPayment_WhenCheckoutIsOpenAndUnpaid_ShouldExpireBeforeCancellingLocally(PaymentStatus paymentStatus)
            throws Exception {
        var persistedPayment = createPaymentAttempt(paymentStatus, PaymentProvider.STRIPE);
        var cancelledPaymentResponse = createCancelledPaymentResponse();
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenReturn(createCheckoutSession("expired", "unpaid"));
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId)).thenReturn(cancelledPaymentResponse);

        var paymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(paymentResponse).isSameAs(cancelledPaymentResponse);
        var cancellationOrder = inOrder(sessionService, paymentAttemptTransitionService);
        cancellationOrder.verify(sessionService).retrieve(CHECKOUT_ID);
        cancellationOrder.verify(sessionService).expire(CHECKOUT_ID);
        cancellationOrder.verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
        assertThat(persistedPayment.getStatus()).isEqualTo(paymentStatus);
    }

    @Test
    void cancelPayment_WhenCheckoutIsAlreadyExpired_ShouldCancelLocallyWithoutExpiringAgain() throws Exception {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        var cancelledPaymentResponse = createCancelledPaymentResponse();
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("expired", "unpaid"));
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId)).thenReturn(cancelledPaymentResponse);

        var paymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(paymentResponse).isSameAs(cancelledPaymentResponse);
        verify(sessionService, never()).expire(CHECKOUT_ID);
        verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
    }

    @Test
    void cancelPayment_WhenPaymentIsAlreadyCancelled_ShouldReturnStoredPaymentWithoutCallingStripe() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.CANCELLED, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        var paymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(paymentResponse.id()).isEqualTo(paymentId);
        assertThat(paymentResponse.orderId()).isEqualTo(orderId);
        assertThat(paymentResponse.provider()).isEqualTo(PaymentProvider.STRIPE);
        assertThat(paymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(paymentResponse.amount()).isEqualByComparingTo("246.00");
        verifyNoInteractions(stripeClient, paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenPaymentDoesNotExist_ShouldRejectWithoutEffects() {
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class)
                .hasMessage("Payment attempt not found.");
        verifyNoInteractions(stripeClient, paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutEffects() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        UUID anotherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(anotherOrderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(stripeClient, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = { "SUCCEEDED", "FAILED" })
    void cancelPayment_WhenPaymentIsClosed_ShouldRejectBeforeCallingStripe(PaymentStatus paymentStatus) {
        var persistedPayment = createPaymentAttempt(paymentStatus, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        verifyNoInteractions(stripeClient, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "PAYPAL", "NONE" })
    void cancelPayment_WhenProviderIsNotStripe_ShouldRejectWithoutEffects(PaymentProvider provider) {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, provider);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payments are currently supported only for STRIPE.");
        verifyNoInteractions(stripeClient, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void cancelPayment_WhenCheckoutIdIsMissing_ShouldRejectWithoutEffects(String checkoutId) {
        var persistedPayment = mock(PaymentAttemptEntity.class);
        when(persistedPayment.getOrderId()).thenReturn(orderId);
        when(persistedPayment.getStatus()).thenReturn(PaymentStatus.PROCESSING);
        when(persistedPayment.getProvider()).thenReturn(PaymentProvider.STRIPE);
        when(persistedPayment.getProviderCheckoutId()).thenReturn(checkoutId);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment cancellation requires confirmation of the provider checkout.");
        verifyNoInteractions(stripeClient, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @CsvSource({ "open,paid", "open,no_payment_required", "complete,paid", "complete,unpaid", "unknown,unpaid" })
    void cancelPayment_WhenCheckoutCannotBeExpired_ShouldRejectWithoutCancellingLocally(
            String checkoutStatus, String paymentStatus) throws Exception {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession(checkoutStatus, paymentStatus));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        verify(sessionService, never()).expire(CHECKOUT_ID);
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "open", "complete" })
    void cancelPayment_WhenExpirationIsNotConfirmed_ShouldNotCancelLocally(String returnedStatus) throws Exception {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenReturn(createCheckoutSession(returnedStatus, "unpaid"));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Stripe checkout expiration could not be confirmed.");
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenStripeLookupFails_ShouldPreserveCauseWithoutCancellingLocally() throws Exception {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        var connectionFailure = new ApiConnectionException("Stripe lookup timed out.");
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenThrow(connectionFailure);

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.")
                .hasCause(connectionFailure);
        verify(sessionService, never()).expire(CHECKOUT_ID);
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenStripeExpirationFails_ShouldPreserveCauseWithoutCancellingLocally() throws Exception {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        var connectionFailure = new ApiConnectionException("Stripe expiration timed out.");
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(createCheckoutSession("open", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenThrow(connectionFailure);

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.")
                .hasCause(connectionFailure);
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenLocalCancellationFailsAfterExpiration_ShouldRetryWithoutExpiringAgain() throws Exception {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        var localCancellationFailure = new DataAccessResourceFailureException("Database unavailable.");
        var cancelledPaymentResponse = createCancelledPaymentResponse();
        mockStripeSessionService();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(sessionService.retrieve(CHECKOUT_ID)).thenReturn(
                createCheckoutSession("open", "unpaid"), createCheckoutSession("expired", "unpaid"));
        when(sessionService.expire(CHECKOUT_ID)).thenReturn(createCheckoutSession("expired", "unpaid"));
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId))
                .thenThrow(localCancellationFailure).thenReturn(cancelledPaymentResponse);

        Throwable firstCancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));
        var retriedPaymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(firstCancellationFailure).isSameAs(localCancellationFailure);
        assertThat(retriedPaymentResponse).isSameAs(cancelledPaymentResponse);
        verify(sessionService).expire(CHECKOUT_ID);
        var cancellationOrder = inOrder(sessionService, paymentAttemptTransitionService);
        cancellationOrder.verify(sessionService).retrieve(CHECKOUT_ID);
        cancellationOrder.verify(sessionService).expire(CHECKOUT_ID);
        cancellationOrder.verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
        cancellationOrder.verify(sessionService).retrieve(CHECKOUT_ID);
        cancellationOrder.verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
    }

    @Test
    void cancelPayment_WhenTransactionIsAlreadyActive_ShouldRejectBeforeReadingPayment() {
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable cancellationFailure = catchThrowable(
                    () -> paymentCancellationService.cancelPayment(orderId, paymentId));

            assertThat(cancellationFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Payment cancellation must run outside a database transaction.");
            verifyNoInteractions(paymentAttemptRepository, stripeClient, paymentAttemptTransitionService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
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

    private PaymentAttemptEntity createPaymentAttempt(PaymentStatus status, PaymentProvider provider) {
        return PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(provider)
                .status(status)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .idempotencyKey("cancellation-key")
                .providerCheckoutId(CHECKOUT_ID)
                .checkoutUrl(CHECKOUT_URL)
                .build();
    }

    private PaymentAttemptResponse createCancelledPaymentResponse() {
        return PaymentAttemptResponse.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(PaymentProvider.STRIPE)
                .status(PaymentStatus.CANCELLED)
                .amount(new BigDecimal("246.00"))
                .idempotencyKey("cancellation-key")
                .build();
    }
}
