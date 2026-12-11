package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeRefundService;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.Refund;

@ExtendWith(MockitoExtension.class)
class PaymentRefundServiceTest {

    private static final String PROVIDER_REFUND_ID = "re_refund";
    private static final String FAILURE_REASON = "declined";
    private static final String PROVIDER_PAYMENT_ID = "pi_payment";

    @Mock
    private StripeRefundService stripeRefundService;
    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private PaymentRefundRepository paymentRefundRepository;
    @Mock
    private TransactionTemplate transactionTemplate;
    @InjectMocks
    private PaymentRefundService paymentRefundService;

    private UUID orderId;
    private UUID paymentId;
    private UUID refundId;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
        refundId = UUID.randomUUID();
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> transactionCallback = invocation.getArgument(0);
            return transactionCallback.doInTransaction(new SimpleTransactionStatus());
        });
    }

    @ParameterizedTest
    @CsvSource({ "pending,PENDING",
            "succeeded,SUCCEEDED",
            "failed,FAILED",
            "requires_action,REQUIRES_ACTION",
            "canceled,CANCELLED" })
    void initializeRefund_WhenStripeConfirmsResult_ShouldSaveReferenceAndReturnRefund(
            String stripeStatus, RefundStatus refundStatus) throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        var stripeRefund = createStripeRefund(stripeStatus);
        mockNewRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID)).thenReturn(stripeRefund);
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(paymentRefund));

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.paymentAttemptId()).isEqualTo(paymentId);
        assertThat(paymentRefundResponse.amount()).isEqualByComparingTo("246.00");
        assertThat(paymentRefundResponse.currency()).isEqualTo(Currency.MXN);
        assertThat(paymentRefundResponse.status()).isEqualTo(refundStatus);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentAttempt.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        var refundOperations = inOrder(paymentAttemptRepository, paymentRefundRepository, stripeRefundService);
        refundOperations.verify(paymentAttemptRepository).findByIdForUpdate(paymentId);
        refundOperations.verify(paymentRefundRepository).findByIdempotencyKey(paymentAttempt.getIdempotencyKey());
        refundOperations.verify(paymentRefundRepository).save(any(PaymentRefundEntity.class));
        refundOperations.verify(stripeRefundService).createRefund(refundId, PROVIDER_PAYMENT_ID);
        refundOperations.verify(paymentRefundRepository).findByIdForUpdate(refundId);
        refundOperations.verify(paymentRefundRepository).save(paymentRefund);
    }

    @Test
    void initializeRefund_WhenStripeConfirmsFailure_ShouldKeepFailureReason() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        mockNewRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID))
                .thenReturn(createStripeRefund("failed"));
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(paymentRefund));

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.failureReason()).isEqualTo(FAILURE_REASON);
        assertThat(paymentRefund.getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @Test
    void initializeRefund_WhenPaymentIsMissing_ShouldRejectWithoutCallingStripe() {
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.empty());

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(paymentRefundRepository, stripeRefundService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "SUCCEEDED")
    void initializeRefund_WhenPaymentDidNotSucceed_ShouldRejectWithoutCreatingRefund(PaymentStatus paymentStatus) {
        var paymentAttempt = createPayment(paymentStatus, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only succeeded payments can be refunded.");
        verifyNoInteractions(paymentRefundRepository, stripeRefundService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "PAYPAL", "NONE" })
    void initializeRefund_WhenProviderIsNotStripe_ShouldRejectWithoutCreatingRefund(PaymentProvider paymentProvider) {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, paymentProvider);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund is currently supported only for STRIPE.");
        verifyNoInteractions(paymentRefundRepository, stripeRefundService);
    }

    @Test
    void initializeRefund_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutCreatingRefund() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));
        UUID anotherOrderId = UUID.randomUUID();

        Throwable refundFailure = catchThrowable(
                () -> paymentRefundService.initializeRefund(anotherOrderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(paymentRefundRepository, stripeRefundService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void initializeRefund_WhenPaymentKeyIsMissing_ShouldRejectWithoutCreatingRefund(String idempotencyKey) {
        var paymentAttempt = mock(PaymentAttemptEntity.class);
        when(paymentAttempt.getStatus()).thenReturn(PaymentStatus.SUCCEEDED);
        when(paymentAttempt.getProvider()).thenReturn(PaymentProvider.STRIPE);
        when(paymentAttempt.getOrderId()).thenReturn(orderId);
        when(paymentAttempt.getIdempotencyKey()).thenReturn(idempotencyKey);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment must have idempotency key.");
        verifyNoInteractions(paymentRefundRepository, stripeRefundService);
    }

    @Test
    void initializeRefund_WhenExistingRefundBelongsToAnotherPayment_ShouldRejectWithoutEffects() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var anotherPayment = PaymentAttemptEntity.builder().id(UUID.randomUUID()).orderId(orderId)
                .provider(PaymentProvider.STRIPE).providerRef(PROVIDER_PAYMENT_ID)
                .status(PaymentStatus.SUCCEEDED).amount(new BigDecimal("246.00")).build();
        var paymentRefund = createRefund(anotherPayment);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));
        when(paymentRefundRepository.findByIdempotencyKey(paymentAttempt.getIdempotencyKey()))
                .thenReturn(Optional.of(paymentRefund));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refunded payment must come from the requested payment.");
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenRefundIsPending_ShouldReturnStoredResultWithoutCallingStripe() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);
        mockExistingRefund(paymentAttempt, paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.PENDING);
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenRefundIsRequiresAction_ShouldReturnStoredResultWithoutCallingStripe() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);
        mockExistingRefund(paymentAttempt, paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.REQUIRES_ACTION);
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenRefundIsSucceeded_ShouldReturnStoredResultWithoutCallingStripe() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        mockExistingRefund(paymentAttempt, paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenRefundIsFailed_ShouldReturnStoredResultWithoutCallingStripe() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);
        mockExistingRefund(paymentAttempt, paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.FAILED);
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenRefundIsCancelled_ShouldReturnStoredResultWithoutCallingStripe() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);
        mockExistingRefund(paymentAttempt, paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.CANCELLED);
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenCreatedRefundExists_ShouldReuseItsIdForStripe() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        mockExistingRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID))
                .thenReturn(createStripeRefund("succeeded"));
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(paymentRefund));
        when(paymentRefundRepository.save(paymentRefund)).thenReturn(paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(paymentRefundRepository).save(paymentRefund);
        verify(stripeRefundService).createRefund(refundId, PROVIDER_PAYMENT_ID);
    }

    @Test
    void initializeRefund_WhenStripeFails_ShouldPreserveCreatedRefundAndCause() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        var stripeFailure = new ApiConnectionException("Stripe did not respond.");
        mockNewRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID)).thenThrow(stripeFailure);

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Refunding error with Stripe.").hasCause(stripeFailure);
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void initializeRefund_WhenStripeStatusIsUnknown_ShouldPreserveCreatedRefund() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        mockNewRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID))
                .thenReturn(createStripeRefund("unknown_status"));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(IllegalStateException.class).hasMessage("Unknown Stripe refund status.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(paymentRefundRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void initializeRefund_WhenRefundDisappearsBeforeSavingProviderResult_ShouldReject() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        mockNewRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID))
                .thenReturn(createStripeRefund("succeeded"));
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.empty());

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentRefundNotFoundException.class);
        verify(paymentRefundRepository).save(any());
    }

    @Test
    void initializeRefund_WhenTransactionIsAlreadyActive_ShouldRejectBeforeReadingPayment() {
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

            assertThat(refundFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Refund coordination must run outside a database transaction.");
            verifyNoInteractions(paymentAttemptRepository, paymentRefundRepository, stripeRefundService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
    }

    @Test
    void initializeRefund_WhenCreatingRefund_ShouldCopyPaymentAndLocalKeyBeforeCallingStripe() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var paymentRefund = createRefund(paymentAttempt);
        var refundCaptor = ArgumentCaptor.forClass(PaymentRefundEntity.class);
        mockNewRefund(paymentAttempt, paymentRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID))
                .thenReturn(createStripeRefund("succeeded"));
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(paymentRefund));

        paymentRefundService.initializeRefund(orderId, paymentId);

        verify(paymentRefundRepository, times(2)).save(refundCaptor.capture());
        var preparedRefund = refundCaptor.getAllValues().getFirst();
        assertThat(preparedRefund.getPaymentAttempt()).isSameAs(paymentAttempt);
        assertThat(preparedRefund.getIdempotencyKey()).isEqualTo(paymentAttempt.getIdempotencyKey());
        assertThat(preparedRefund.getProviderPaymentRef()).isEqualTo(PROVIDER_PAYMENT_ID);
        assertThat(preparedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(preparedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
    }

    @Test
    void initializeRefund_WhenMatchingPaymentIdsAreDifferentObjects_ShouldReuseExistingRefund() {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var separatelyLoadedPayment = PaymentAttemptEntity.builder()
                .id(UUID.fromString(paymentId.toString())).orderId(orderId)
                .provider(PaymentProvider.STRIPE).providerRef(PROVIDER_PAYMENT_ID)
                .status(PaymentStatus.SUCCEEDED).amount(new BigDecimal("246.00"))
                .idempotencyKey(paymentAttempt.getIdempotencyKey()).build();
        var paymentRefund = createRefund(separatelyLoadedPayment);
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        mockExistingRefund(paymentAttempt, paymentRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(separatelyLoadedPayment.getId()).isEqualTo(paymentAttempt.getId())
                .isNotSameAs(paymentAttempt.getId());
        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        verifyNoInteractions(stripeRefundService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenSavingProviderResult_ShouldUpdateFreshlyLoadedRefund() throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var preparedRefund = createRefund(paymentAttempt);
        var freshlyLoadedRefund = createRefund(paymentAttempt);
        freshlyLoadedRefund.markAsPending(PROVIDER_REFUND_ID);
        mockExistingRefund(paymentAttempt, preparedRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID))
                .thenReturn(createStripeRefund("succeeded"));
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(freshlyLoadedRefund));
        when(paymentRefundRepository.save(freshlyLoadedRefund)).thenReturn(freshlyLoadedRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(freshlyLoadedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(paymentRefundRepository).save(freshlyLoadedRefund);
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void initializeRefund_WhenWebhookConfirmsSuccessBeforeInitialStripeResponse_ShouldReturnConfirmedSuccess(
            String delayedStripeStatus) throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var preparedRefund = createRefund(paymentAttempt);
        var persistedRefund = createRefund(paymentAttempt);
        var delayedStripeResponse = createStripeRefund(delayedStripeStatus);
        mockExistingRefund(paymentAttempt, preparedRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID)).thenAnswer(invocation -> {
            persistedRefund.markAsSucceeded(PROVIDER_REFUND_ID);
            return delayedStripeResponse;
        });
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(persistedRefund));

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(refundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefundResponse.failureReason()).isNull();
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(stripeRefundService).createRefund(refundId, PROVIDER_PAYMENT_ID);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void initializeRefund_WhenDelayedStripeResponseHasDifferentReference_ShouldRejectWithoutChangingConfirmedRefund(
            String delayedStripeStatus) throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var preparedRefund = createRefund(paymentAttempt);
        var persistedRefund = createRefund(paymentAttempt);
        var delayedStripeResponse = createStripeRefund(delayedStripeStatus);
        delayedStripeResponse.setId("re_another_refund");
        mockExistingRefund(paymentAttempt, preparedRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID)).thenAnswer(invocation -> {
            persistedRefund.markAsSucceeded(PROVIDER_REFUND_ID);
            return delayedStripeResponse;
        });
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(persistedRefund));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertThat(persistedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(persistedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(stripeRefundService).createRefund(refundId, PROVIDER_PAYMENT_ID);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void initializeRefund_WhenDelayedStripeResponseHasMissingReference_ShouldRejectWithoutChangingConfirmedRefund(
            String providerRefundId) throws Exception {
        var paymentAttempt = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var preparedRefund = createRefund(paymentAttempt);
        var persistedRefund = createRefund(paymentAttempt);
        var delayedStripeResponse = createStripeRefund("pending");
        delayedStripeResponse.setId(providerRefundId);
        mockExistingRefund(paymentAttempt, preparedRefund);
        when(stripeRefundService.createRefund(refundId, PROVIDER_PAYMENT_ID)).thenAnswer(invocation -> {
            persistedRefund.markAsSucceeded(PROVIDER_REFUND_ID);
            return delayedStripeResponse;
        });

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider refund ID is empty.");
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertThat(persistedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(persistedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(paymentRefundRepository, never()).findByIdForUpdate(any());
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "PENDING", "REQUIRES_ACTION" })
    void recoverRefundPayment_WhenRefundIsOpenWithoutProviderReference_ShouldReturnWithoutChanges(RefundStatus refundStatus) {
        var existingRefund = createRecoverableRefund(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE), refundStatus);
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        var recoveredRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isSameAs(existingRefund);
        assertThat(recoveredRefund.getStatus()).isEqualTo(refundStatus);
        assertThat(recoveredRefund.getProviderRefundId()).isNull();
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void recoverRefundPayment_WhenProviderDiffers_ShouldReadRefundWithoutProviderRestriction(PaymentProvider paymentProvider) {
        var existingRefund = createRefund(createPayment(PaymentStatus.SUCCEEDED, paymentProvider));
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        var recoveredRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isSameAs(existingRefund);
        assertThat(recoveredRefund.getProvider()).isEqualTo(paymentProvider);
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @Test
    void recoverRefundPayment_WhenRefundDoesNotExist_ShouldRejectWithoutCreatingIt() {
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.empty());

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(PaymentRefundNotFoundException.class)
                .hasMessage("Payment refund not found.");
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @Test
    void recoverRefundPayment_WhenRefundBelongsToAnotherPayment_ShouldRejectWithoutChangingAssociation() {
        var existingRefund = createRefund(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE));
        UUID anotherPaymentId = UUID.randomUUID();
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, anotherPaymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(PaymentNotFoundException.class)
                .hasMessage("Payment ID does not match with persisted refund.");
        assertThat(existingRefund.getPaymentAttempt().getId()).isEqualTo(paymentId);
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @Test
    void recoverRefundPayment_WhenOrderDoesNotMatch_ShouldRejectWithoutChangingRefund() {
        var existingRefund = createRefund(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE));
        UUID anotherOrderId = UUID.randomUUID();
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(anotherOrderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(PaymentNotFoundException.class)
                .hasMessage("Order Id is different from persisted payment.");
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void recoverRefundPayment_WhenRefundIsTerminal_ShouldRejectWithoutEffects(RefundStatus refundStatus) {
        var existingRefund = createRefundWithStatus(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE), refundStatus);
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only 'open' refunds can be recovered.");
        assertThat(existingRefund.getStatus()).isEqualTo(refundStatus);
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void recoverRefundPayment_WhenProviderReferenceAlreadyExists_ShouldRejectWithoutEffects(RefundStatus refundStatus) {
        var existingRefund = createRefundWithStatus(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE), refundStatus);
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund has already a provider refund ID.");
        assertThat(existingRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = "SUCCEEDED", mode = EnumSource.Mode.EXCLUDE)
    void recoverRefundPayment_WhenOriginalPaymentDidNotSucceed_ShouldRejectWithoutEffects(PaymentStatus paymentStatus) {
        var existingRefund = createRefund(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE));
        ReflectionTestUtils.setField(existingRefund.getPaymentAttempt(), "status", paymentStatus);
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only succeeded payments can be refunded.");
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void recoverRefundPayment_WhenPaymentKeyIsMissing_ShouldRejectWithoutEffects(String paymentKey) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var existingRefund = createRefund(originalPayment);
        var paymentWithoutKey = mock(PaymentAttemptEntity.class);
        when(paymentWithoutKey.getId()).thenReturn(paymentId);
        when(paymentWithoutKey.getOrderId()).thenReturn(orderId);
        when(paymentWithoutKey.getStatus()).thenReturn(PaymentStatus.SUCCEEDED);
        when(paymentWithoutKey.getIdempotencyKey()).thenReturn(paymentKey);
        var refundWithoutPaymentKey = mock(PaymentRefundEntity.class);
        when(refundWithoutPaymentKey.getPaymentAttempt()).thenReturn(paymentWithoutKey);
        when(refundWithoutPaymentKey.getStatus()).thenReturn(existingRefund.getStatus());
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(refundWithoutPaymentKey));

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment must have idempotency key.");
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    @Test
    void recoverRefundPayment_WhenIdsHaveEqualValuesButDifferentInstances_ShouldReturnExistingRefund() {
        var existingRefund = createRefund(createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE));
        UUID equalPaymentId = UUID.fromString(paymentId.toString());
        UUID equalOrderId = UUID.fromString(orderId.toString());
        when(paymentRefundRepository.findByIdForUpdate(refundId)).thenReturn(Optional.of(existingRefund));

        var recoveredRefund = paymentRefundService.recoverRefundPayment(equalOrderId, equalPaymentId, refundId);

        assertThat(recoveredRefund).isSameAs(existingRefund);
        assertThat(equalPaymentId).isEqualTo(paymentId).isNotSameAs(paymentId);
        assertThat(equalOrderId).isEqualTo(orderId).isNotSameAs(orderId);
        verifyRecoveryDidNotWriteOrCallProvider();
    }

    private PaymentRefundEntity createRecoverableRefund(PaymentAttemptEntity paymentAttempt, RefundStatus refundStatus) {
        var paymentRefund = createRefund(paymentAttempt);
        ReflectionTestUtils.setField(paymentRefund, "status", refundStatus);
        return paymentRefund;
    }

    private void verifyRecoveryDidNotWriteOrCallProvider() {
        verify(paymentRefundRepository).findByIdForUpdate(refundId);
        verify(paymentRefundRepository, never()).save(any());
        verify(paymentRefundRepository, never()).findByIdempotencyKey(any());
        verifyNoInteractions(paymentAttemptRepository, stripeRefundService, transactionTemplate);
    }

    private PaymentRefundEntity createRefundWithStatus(PaymentAttemptEntity paymentAttempt, RefundStatus refundStatus) {
        var paymentRefund = createRefund(paymentAttempt);
        switch (refundStatus) {
            case CREATED -> {
            }
            case PENDING -> paymentRefund.markAsPending(PROVIDER_REFUND_ID);
            case REQUIRES_ACTION -> paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);
            case SUCCEEDED -> paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
            case FAILED -> paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);
            case CANCELLED -> paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);
            default -> throw new IllegalArgumentException("Unsupported refund status for test data.");
        }
        return paymentRefund;
    }

    private void mockNewRefund(PaymentAttemptEntity paymentAttempt, PaymentRefundEntity paymentRefund) {
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));
        when(paymentRefundRepository.findByIdempotencyKey(paymentAttempt.getIdempotencyKey()))
                .thenReturn(Optional.empty());
        when(paymentRefundRepository.save(any(PaymentRefundEntity.class))).thenReturn(paymentRefund);
    }

    private void mockExistingRefund(PaymentAttemptEntity paymentAttempt, PaymentRefundEntity paymentRefund) {
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(paymentAttempt));
        when(paymentRefundRepository.findByIdempotencyKey(paymentAttempt.getIdempotencyKey()))
                .thenReturn(Optional.of(paymentRefund));
    }

    private PaymentAttemptEntity createPayment(PaymentStatus paymentStatus, PaymentProvider paymentProvider) {
        return PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .status(paymentStatus)
                .provider(paymentProvider)
                .providerRef(PROVIDER_PAYMENT_ID)
                .idempotencyKey("payment-key")
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .build();
    }

    private PaymentRefundEntity createRefund(PaymentAttemptEntity paymentAttempt) {
        return PaymentRefundEntity.builder()
                .id(refundId)
                .paymentAttempt(paymentAttempt)
                .idempotencyKey(paymentAttempt.getIdempotencyKey())
                .build();
    }

    private Refund createStripeRefund(String stripeStatus) {
        var stripeRefund = new Refund();
        stripeRefund.setId(PROVIDER_REFUND_ID);
        stripeRefund.setStatus(stripeStatus);
        stripeRefund.setFailureReason(FAILURE_REASON);
        return stripeRefund;
    }
}
