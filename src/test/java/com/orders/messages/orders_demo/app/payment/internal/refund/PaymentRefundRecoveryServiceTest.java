package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;

@ExtendWith(MockitoExtension.class)
class PaymentRefundRecoveryServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    private static final String PAYMENT_REFERENCE = "original-payment";

    @Mock
    private PaymentRefundService paymentRefundService;
    @Mock
    private RefundProviderGatewayResolver refundProviderGatewayResolver;
    @Mock
    private RefundProviderGateway refundProviderGateway;

    private PaymentRefundRecoveryService paymentRefundRecoveryService;
    private UUID orderId;
    private UUID paymentId;
    private UUID refundId;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
        refundId = UUID.randomUUID();
        paymentRefundRecoveryService = new PaymentRefundRecoveryService(
                paymentRefundService, Clock.fixed(NOW, ZoneOffset.UTC), refundProviderGatewayResolver);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = "UNKNOWN", mode = EnumSource.Mode.EXCLUDE)
    void recoverRefund_WhenProviderReturnsKnownStatus_ShouldReturnSameResult(RefundStatus refundStatus) {
        var recoverableRefund = createRefund(PaymentProvider.STRIPE, NOW.minusSeconds(3600));
        var providerResult = createProviderResult(refundStatus);
        mockRecoverableRefund(recoverableRefund);
        when(refundProviderGateway.recoverRefund(any())).thenReturn(providerResult);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).containsSame(providerResult);
        verify(refundProviderGateway).recoverRefund(new RefundRecoveryRequest(refundId, PAYMENT_REFERENCE, true));
        assertThat(recoverableRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(recoverableRefund.getProviderRefundId()).isNull();
    }

    @ParameterizedTest
    @CsvSource({
            "0,true",
            "1,true",
            "82799,true",
            "82800,false",
            "90000,false",
            "-1,false"
    })
    void recoverRefund_WhenEvaluatingCreationWindow_ShouldAlwaysQueryProviderWithCorrectPermission(
            long refundAgeInSeconds, boolean canRetryCreation) {
        var recoverableRefund = createRefund(PaymentProvider.STRIPE, NOW.minusSeconds(refundAgeInSeconds));
        var providerResult = createProviderResult(RefundStatus.SUCCEEDED);
        mockRecoverableRefund(recoverableRefund);
        when(refundProviderGateway.recoverRefund(any())).thenReturn(providerResult);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).containsSame(providerResult);
        verify(refundProviderGateway).recoverRefund(
                new RefundRecoveryRequest(refundId, PAYMENT_REFERENCE, canRetryCreation));
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void recoverRefund_WhenProviderDiffers_ShouldResolveGatewayUsingRefundProvider(PaymentProvider paymentProvider) {
        var recoverableRefund = createRefund(paymentProvider, NOW.minusSeconds(3600));
        var providerResult = createProviderResult(RefundStatus.PENDING);
        mockRecoverableRefund(recoverableRefund);
        when(refundProviderGateway.recoverRefund(any())).thenReturn(providerResult);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).containsSame(providerResult);
        var recoveryOperations = inOrder(paymentRefundService, refundProviderGatewayResolver, refundProviderGateway);
        recoveryOperations.verify(paymentRefundService).recoverRefundPayment(orderId, paymentId, refundId);
        recoveryOperations.verify(refundProviderGatewayResolver).resolve(paymentProvider);
        recoveryOperations.verify(refundProviderGateway).recoverRefund(
                new RefundRecoveryRequest(refundId, PAYMENT_REFERENCE, true));
        verifyNoMoreInteractions(paymentRefundService, refundProviderGatewayResolver, refundProviderGateway);
    }

    @Test
    void recoverRefund_WhenProviderReturnsUnknown_ShouldReturnEmptyWithoutChangingLocalRefund() {
        var recoverableRefund = createRefund(PaymentProvider.STRIPE, NOW.minusSeconds(90000));
        var unknownResult = new RefundProviderResult(RefundStatus.UNKNOWN, null, null, null, null, null);
        mockRecoverableRefund(recoverableRefund);
        when(refundProviderGateway.recoverRefund(any())).thenReturn(unknownResult);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        assertThat(recoverableRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(recoverableRefund.getProviderRefundId()).isNull();
        verify(refundProviderGateway).recoverRefund(new RefundRecoveryRequest(refundId, PAYMENT_REFERENCE, false));
    }

    @Test
    void recoverRefund_WhenRefundCannotBeRecovered_ShouldReturnEmptyWithoutResolvingGateway() {
        when(paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId))
                .thenThrow(new InvalidPaymentStateException("Only 'open' refunds can be recovered."));

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        verifyNoInteractions(refundProviderGatewayResolver, refundProviderGateway);
    }

    @Test
    void recoverRefund_WhenRefundDoesNotExist_ShouldReturnEmptyWithoutCallingProvider() {
        var missingRefundFailure = new PaymentRefundNotFoundException();
        when(paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId)).thenThrow(missingRefundFailure);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        verifyNoInteractions(refundProviderGatewayResolver, refundProviderGateway);
    }

    @Test
    void recoverRefund_WhenPaymentDoesNotMatch_ShouldReturnEmptyWithoutCallingProvider() {
        var paymentMismatchFailure = new PaymentNotFoundException("Payment ID does not match with persisted refund.");
        when(paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId)).thenThrow(paymentMismatchFailure);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        verifyNoInteractions(refundProviderGatewayResolver, refundProviderGateway);
    }

    @Test
    void recoverRefund_WhenProviderHasNoGateway_ShouldPropagateFailure() {
        var recoverableRefund = createRefund(PaymentProvider.PAYPAL, NOW.minusSeconds(3600));
        var unsupportedProviderFailure = new InvalidPaymentStateException("Refund provider is not supported: PAYPAL");
        when(paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId)).thenReturn(recoverableRefund);
        when(refundProviderGatewayResolver.resolve(PaymentProvider.PAYPAL)).thenThrow(unsupportedProviderFailure);

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isSameAs(unsupportedProviderFailure);
        verifyNoInteractions(refundProviderGateway);
    }

    @Test
    void recoverRefund_WhenProviderRequestFails_ShouldPropagateFailureWithoutChangingRefund() {
        var recoverableRefund = createRefund(PaymentProvider.STRIPE, NOW.minusSeconds(3600));
        var providerFailure = new PaymentProviderException("Cannot recover provider refund.");
        mockRecoverableRefund(recoverableRefund);
        when(refundProviderGateway.recoverRefund(any())).thenThrow(providerFailure);

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isSameAs(providerFailure);
        assertThat(recoverableRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(recoverableRefund.getProviderRefundId()).isNull();
    }

    @Test
    void recoverRefund_WhenCallerTransactionIsActive_ShouldRejectBeforeReadingRefund() {
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable recoveryFailure = catchThrowable(() -> paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId));

            assertThat(recoveryFailure).isExactlyInstanceOf(IllegalStateException.class)
                    .hasMessage("Refund recovery must run outside a database transaction.");
            verifyNoInteractions(paymentRefundService, refundProviderGatewayResolver, refundProviderGateway);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
    }

    private PaymentRefundEntity createRefund(PaymentProvider paymentProvider, Instant createdAt) {
        var originalPayment = PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(paymentProvider)
                .providerRef(PAYMENT_REFERENCE)
                .status(PaymentStatus.SUCCEEDED)
                .idempotencyKey("payment-key")
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .build();
        var paymentRefund = PaymentRefundEntity.builder()
                .id(refundId)
                .paymentAttempt(originalPayment)
                .idempotencyKey("refund-key")
                .build();
        ReflectionTestUtils.setField(paymentRefund, "createdAt", createdAt);
        return paymentRefund;
    }

    private RefundProviderResult createProviderResult(RefundStatus refundStatus) {
        return new RefundProviderResult(refundStatus, "provider-refund", PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, "declined");
    }

    private void mockRecoverableRefund(PaymentRefundEntity recoverableRefund) {
        when(paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId)).thenReturn(recoverableRefund);
        when(refundProviderGatewayResolver.resolve(recoverableRefund.getProvider())).thenReturn(refundProviderGateway);
    }
}
