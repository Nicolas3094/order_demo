package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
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
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.api.RefundReason;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;

import jakarta.persistence.EntityManager;

@ExtendWith(MockitoExtension.class)
class PaymentRefundServiceTest {

    private static final String PROVIDER_REFUND_ID = "re_refund";
    private static final String FAILURE_REASON = "declined";
    private static final String PROVIDER_PAYMENT_ID = "pi_payment";

    @Mock
    private RefundProviderGateway refundProviderGateway;
    @Mock
    private PaymentRefundTransitionService paymentRefundTransitionService;
    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private PaymentRefundRepository paymentRefundRepository;
    @Mock
    private EntityManager entityManager;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private RefundProviderGatewayResolver refundProviderGatewayResolver;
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
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void initializeRefund_WhenProviderReturnsResult_ShouldDelegateTransitionAndReturnItsResponse(RefundStatus refundStatus) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var newRefund = createRefund(originalPayment);
        var providerResult = createProviderResult(refundStatus);
        var transitionResponse = createRefundResponse(refundStatus);
        mockNewRefund(originalPayment, newRefund);
        mockProviderResult(newRefund, providerResult);
        when(paymentRefundTransitionService.transitionRefundState(providerResult, refundId)).thenReturn(transitionResponse);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse).isSameAs(transitionResponse);
        assertThat(newRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        var refundOperations = inOrder(entityManager, paymentAttemptRepository, paymentRefundRepository,
                refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
        refundOperations.verify(paymentAttemptRepository).findByIdForUpdate(paymentId);
        refundOperations.verify(paymentRefundRepository).findByIdempotencyKey(originalPayment.getIdempotencyKey());
        refundOperations.verify(paymentRefundRepository).save(any(PaymentRefundEntity.class));
        refundOperations.verify(entityManager).detach(any(PaymentRefundEntity.class));
        refundOperations.verify(refundProviderGatewayResolver).resolve(PaymentProvider.STRIPE);
        refundOperations.verify(refundProviderGateway).createRefund(new RefundProviderRequest(refundId, PROVIDER_PAYMENT_ID, null));
        refundOperations.verify(paymentRefundTransitionService).transitionRefundState(providerResult, refundId);
        verify(paymentRefundRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void initializeRefund_WhenCreatingLocalRefund_ShouldCopyOriginalPaymentBeforeCallingProvider() {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var storedRefund = createRefund(originalPayment);
        var providerResult = createProviderResult(RefundStatus.PENDING);
        var refundCaptor = ArgumentCaptor.forClass(PaymentRefundEntity.class);
        mockNewRefund(originalPayment, storedRefund);
        mockProviderResult(storedRefund, providerResult);
        when(paymentRefundTransitionService.transitionRefundState(providerResult, refundId))
                .thenReturn(createRefundResponse(RefundStatus.PENDING));

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        verify(paymentRefundRepository).save(refundCaptor.capture());
        var preparedRefund = refundCaptor.getValue();
        assertThat(preparedRefund.getPaymentAttempt()).isSameAs(originalPayment);
        assertThat(preparedRefund.getIdempotencyKey()).isEqualTo(originalPayment.getIdempotencyKey());
        assertThat(preparedRefund.getProvider()).isEqualTo(originalPayment.getProvider());
        assertThat(preparedRefund.getProviderPaymentRef()).isEqualTo(originalPayment.getProviderRef());
        assertThat(preparedRefund.getAmount()).isEqualByComparingTo(originalPayment.getAmount());
        assertThat(preparedRefund.getCurrency()).isEqualTo(originalPayment.getCurrency());
        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(preparedRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefundResponse.id()).isEqualTo(storedRefund.getId());
        assertThat(originalPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void initializeRefund_WhenProviderDiffers_ShouldResolveMatchingGateway(PaymentProvider paymentProvider) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, paymentProvider);
        var existingRefund = createRefund(originalPayment);
        var providerResult = createProviderResult(RefundStatus.SUCCEEDED);
        var transitionResponse = createRefundResponse(RefundStatus.SUCCEEDED);
        mockExistingRefund(originalPayment, existingRefund);
        mockProviderResult(existingRefund, providerResult);
        when(paymentRefundTransitionService.transitionRefundState(providerResult, refundId)).thenReturn(transitionResponse);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse).isSameAs(transitionResponse);
        verify(refundProviderGatewayResolver).resolve(paymentProvider);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(RefundReason.class)
    void initializeRefund_WhenStoredRefundHasReason_ShouldSendOriginalReason(RefundReason refundReason) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var existingRefund = PaymentRefundEntity.builder()
                .id(refundId)
                .paymentAttempt(originalPayment)
                .idempotencyKey(originalPayment.getIdempotencyKey())
                .reason(refundReason)
                .build();
        var providerResult = createProviderResult(RefundStatus.PENDING);
        mockExistingRefund(originalPayment, existingRefund);
        mockProviderResult(existingRefund, providerResult);
        when(paymentRefundTransitionService.transitionRefundState(providerResult, refundId))
                .thenReturn(createRefundResponse(RefundStatus.PENDING));

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.PENDING);
        verify(refundProviderGateway).createRefund(new RefundProviderRequest(refundId, PROVIDER_PAYMENT_ID, refundReason));
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION", "SUCCEEDED", "FAILED", "CANCELLED" })
    void initializeRefund_WhenRefundAlreadyProcessed_ShouldReturnStoredResponseWithoutResolvingGateway(RefundStatus refundStatus) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var existingRefund = createRefundWithStatus(originalPayment, refundStatus);
        mockExistingRefund(originalPayment, existingRefund);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse).isEqualTo(PaymentRefundMapper.toResponse(existingRefund));
        verifyNoInteractions(refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenPaymentIsMissing_ShouldRejectBeforeCreatingRefund() {
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.empty());

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(paymentRefundRepository, refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = "SUCCEEDED", mode = EnumSource.Mode.EXCLUDE)
    void initializeRefund_WhenPaymentDidNotSucceed_ShouldRejectBeforeCreatingRefund(PaymentStatus paymentStatus) {
        var originalPayment = createPayment(paymentStatus, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(originalPayment));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only succeeded payments can be refunded.");
        verifyNoInteractions(paymentRefundRepository, refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
    }

    @Test
    void initializeRefund_WhenOrderDoesNotMatch_ShouldRejectBeforeCreatingRefund() {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        UUID anotherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(originalPayment));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(anotherOrderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(paymentRefundRepository, refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void initializeRefund_WhenPaymentKeyIsMissing_ShouldRejectBeforeCreatingRefund(String paymentKey) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        ReflectionTestUtils.setField(originalPayment, "idempotencyKey", paymentKey);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(originalPayment));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment must have idempotency key.");
        verifyNoInteractions(paymentRefundRepository, refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
    }

    @Test
    void initializeRefund_WhenExistingRefundBelongsToAnotherPayment_ShouldRejectWithoutChangingAssociation() {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var existingRefund = createRefund(originalPayment);
        UUID anotherPaymentId = UUID.randomUUID();
        ReflectionTestUtils.setField(originalPayment, "id", anotherPaymentId);
        mockExistingRefund(originalPayment, existingRefund);
        var requestedPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(requestedPayment));

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refunded payment must come from the requested payment.");
        assertThat(existingRefund.getPaymentAttempt().getId()).isEqualTo(anotherPaymentId);
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
    }

    @Test
    void initializeRefund_WhenNoGatewaySupportsProvider_ShouldPreservePreparedRefundAndPropagateFailure() {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.PAYPAL);
        var newRefund = createRefund(originalPayment);
        var resolverFailure = new InvalidPaymentStateException("Refund provider is not supported: PAYPAL");
        mockNewRefund(originalPayment, newRefund);
        when(refundProviderGatewayResolver.resolve(PaymentProvider.PAYPAL)).thenThrow(resolverFailure);

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isSameAs(resolverFailure);
        assertThat(newRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verifyNoInteractions(refundProviderGateway, paymentRefundTransitionService);
    }

    @Test
    void initializeRefund_WhenProviderFails_ShouldPreservePreparedRefundAndPropagateFailure() {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var newRefund = createRefund(originalPayment);
        var providerFailure = new PaymentProviderException("Provider request failed.");
        mockNewRefund(originalPayment, newRefund);
        when(refundProviderGatewayResolver.resolve(PaymentProvider.STRIPE)).thenReturn(refundProviderGateway);
        when(refundProviderGateway.createRefund(new RefundProviderRequest(refundId, PROVIDER_PAYMENT_ID, null)))
                .thenThrow(providerFailure);

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isSameAs(providerFailure);
        assertThat(newRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(newRefund.getProviderRefundId()).isNull();
        verifyNoInteractions(paymentRefundTransitionService);
    }

    @Test
    void initializeRefund_WhenTransitionRejectsProviderResult_ShouldPropagateFailure() {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var existingRefund = createRefund(originalPayment);
        var providerResult = createProviderResult(RefundStatus.SUCCEEDED);
        var transitionFailure = new InvalidPaymentStateException("Refund payment reference does not match.");
        mockExistingRefund(originalPayment, existingRefund);
        mockProviderResult(existingRefund, providerResult);
        when(paymentRefundTransitionService.transitionRefundState(providerResult, refundId)).thenThrow(transitionFailure);

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isSameAs(transitionFailure);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void initializeRefund_WhenTransitionKeepsConfirmedSuccess_ShouldReturnCurrentState(RefundStatus delayedStatus) {
        var originalPayment = createPayment(PaymentStatus.SUCCEEDED, PaymentProvider.STRIPE);
        var existingRefund = createRefund(originalPayment);
        var delayedProviderResult = createProviderResult(delayedStatus);
        var confirmedResponse = createRefundResponse(RefundStatus.SUCCEEDED);
        mockExistingRefund(originalPayment, existingRefund);
        mockProviderResult(existingRefund, delayedProviderResult);
        when(paymentRefundTransitionService.transitionRefundState(delayedProviderResult, refundId)).thenReturn(confirmedResponse);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse).isSameAs(confirmedResponse);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void initializeRefund_WhenCallerTransactionIsActive_ShouldRejectBeforeReadingPayment() {
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

            assertThat(refundFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Refund coordination must run outside a database transaction.");
            verifyNoInteractions(paymentAttemptRepository, paymentRefundRepository,
                    refundProviderGatewayResolver, refundProviderGateway, paymentRefundTransitionService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
    }

    private void mockProviderResult(PaymentRefundEntity paymentRefund, RefundProviderResult providerResult) {
        when(refundProviderGatewayResolver.resolve(paymentRefund.getProvider())).thenReturn(refundProviderGateway);
        when(refundProviderGateway.createRefund(new RefundProviderRequest(
                paymentRefund.getId(), paymentRefund.getProviderPaymentRef(), paymentRefund.getReason())))
                .thenReturn(providerResult);
    }

    private RefundProviderResult createProviderResult(RefundStatus refundStatus) {
        return new RefundProviderResult(refundStatus, PROVIDER_REFUND_ID, PROVIDER_PAYMENT_ID,
                new BigDecimal("246.00"), Currency.MXN, FAILURE_REASON);
    }

    private PaymentRefundResponse createRefundResponse(RefundStatus refundStatus) {
        return PaymentRefundResponse.builder()
                .id(refundId)
                .paymentAttemptId(paymentId)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .status(refundStatus)
                .build();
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
        verifyNoInteractions(paymentAttemptRepository, transactionTemplate, refundProviderGatewayResolver,
                refundProviderGateway, paymentRefundTransitionService);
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

}
