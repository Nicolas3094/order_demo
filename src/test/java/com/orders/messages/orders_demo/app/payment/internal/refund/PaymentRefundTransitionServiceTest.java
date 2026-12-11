package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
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
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;

@ExtendWith(MockitoExtension.class)
class PaymentRefundTransitionServiceTest {
    private static final String PAYMENT_REFERENCE = "original-payment";
    private static final String REFUND_REFERENCE = "provider-refund";

    @Mock
    private PaymentRefundRepository paymentRefundRepository;
    @InjectMocks
    private PaymentRefundTransitionService paymentRefundTransitionService;

    private UUID paymentRefundId;
    private PaymentRefundEntity paymentRefund;

    @BeforeEach
    void setUp() {
        paymentRefundId = UUID.randomUUID();
        paymentRefund = createRefundEntity(PaymentProvider.STRIPE);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void transitionRefundState_WhenProviderReferenceIsMissingOrBlank_ShouldRejectWithoutChanges(
            String providerRefundId) {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, providerRefundId, PAYMENT_REFERENCE, new BigDecimal("246.00"), Currency.MXN,
                null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund provider reference is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void transitionRefundState_WhenPaymentReferenceIsMissingOrBlank_ShouldRejectWithoutChanges(
            String paymentReference) {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, REFUND_REFERENCE, paymentReference, new BigDecimal("246.00"), Currency.MXN,
                null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund payment reference is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenAmountIsMissing_ShouldRejectWithoutChanges() {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, REFUND_REFERENCE, PAYMENT_REFERENCE, null, Currency.MXN, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund amount is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenCurrencyIsMissing_ShouldRejectWithoutChanges() {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, REFUND_REFERENCE, PAYMENT_REFERENCE, new BigDecimal("246.00"), null, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund currency is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenStatusIsMissing_ShouldRejectWithoutChanges() {
        var refundResult = new RefundProviderResult(
                null, REFUND_REFERENCE, PAYMENT_REFERENCE, new BigDecimal("246.00"), Currency.MXN, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund status is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void transitionRefundState_WhenResultMatches_ShouldAssociateReferenceAndApplyStatus(RefundStatus receivedStatus) {
        var refundResult = new RefundProviderResult(receivedStatus, REFUND_REFERENCE, PAYMENT_REFERENCE,
                new BigDecimal("246.0000"), Currency.MXN, "declined");
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(paymentRefundRepository.save(paymentRefund)).thenReturn(paymentRefund);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(paymentRefund.getStatus());
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefund.getId());
        assertThat(paymentRefund.getStatus()).isEqualTo(receivedStatus);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(REFUND_REFERENCE);
        verify(paymentRefundRepository).save(paymentRefund);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void transitionRefundState_WhenResultMatches_ShouldWorkRegardlessOfProvider(PaymentProvider provider) {
        paymentRefund = createRefundEntity(provider);
        var refundResult = createRefundResult(RefundStatus.SUCCEEDED);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(paymentRefundRepository.save(paymentRefund)).thenReturn(paymentRefund);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(paymentRefund.getStatus());
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefund.getId());
        assertThat(paymentRefund.getProvider()).isEqualTo(provider);
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(REFUND_REFERENCE);
        verify(paymentRefundRepository).save(paymentRefund);
    }

    @Test
    void transitionRefundState_WhenFailureIsConfirmed_ShouldRecordReason() {
        var refundResult = createRefundResult(RefundStatus.FAILED);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(paymentRefundRepository.save(paymentRefund)).thenReturn(paymentRefund);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(paymentRefund.getStatus());
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefund.getId());
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getFailureReason()).isEqualTo("declined");
    }

    @Test
    void transitionRefundState_WhenPaymentReferenceDiffers_ShouldRejectWithoutChanges() {
        var refundResult = new RefundProviderResult(RefundStatus.SUCCEEDED, REFUND_REFERENCE, "another-payment",
                new BigDecimal("246.00"), Currency.MXN, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund payment reference does not match.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "-1", "245.99", "246.01" })
    void transitionRefundState_WhenAmountDiffers_ShouldRejectWithoutChanges(String amount) {
        var refundResult = new RefundProviderResult(RefundStatus.SUCCEEDED, REFUND_REFERENCE, PAYMENT_REFERENCE,
                new BigDecimal(amount), Currency.MXN, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund amount or currency does not match the registered refund.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = Currency.class, names = "MXN", mode = EnumSource.Mode.EXCLUDE)
    void transitionRefundState_WhenCurrencyDiffers_ShouldRejectWithoutChanges(Currency currency) {
        var refundResult = new RefundProviderResult(RefundStatus.SUCCEEDED, REFUND_REFERENCE, PAYMENT_REFERENCE,
                new BigDecimal("246.00"), currency, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund amount or currency does not match the registered refund.");
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenReferenceDiffers_ShouldNotReplaceStoredReference() {
        paymentRefund.markAsPending("another-refund");
        var refundResult = createRefundResult(RefundStatus.SUCCEEDED);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund reference does not match the registered reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo("another-refund");
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenRefundDoesNotExist_ShouldRejectWithoutSaving() {
        var refundResult = createRefundResult(RefundStatus.SUCCEEDED);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.empty());

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(PaymentRefundNotFoundException.class);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" })
    void transitionRefundState_WhenStatusCannotBeApplied_ShouldRejectWithoutChanges(RefundStatus receivedStatus) {
        var refundResult = createRefundResult(receivedStatus);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(IllegalStateException.class).hasMessage("Unknown refund status.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void transitionRefundState_WhenResultIsDelayedAfterSuccess_ShouldKeepSuccessWithoutSaving(
            RefundStatus receivedStatus) {
        paymentRefund.markAsSucceeded(REFUND_REFERENCE);
        var refundResult = createRefundResult(receivedStatus);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefundId);
        assertThat(paymentRefundResponse.amount()).isEqualByComparingTo(paymentRefund.getAmount());
        assertThat(paymentRefundResponse.currency()).isEqualTo(paymentRefund.getCurrency());
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(REFUND_REFERENCE);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenSuccessIsRepeated_ShouldKeepSameResult() {
        paymentRefund.markAsSucceeded(REFUND_REFERENCE);
        var refundResult = createRefundResult(RefundStatus.SUCCEEDED);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(paymentRefundRepository.save(paymentRefund)).thenReturn(paymentRefund);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(paymentRefund.getStatus());
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefund.getId());
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(REFUND_REFERENCE);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void transitionRefundState_WhenConfirmedFailureArrivesAfterSuccess_ShouldRecordFailure() {
        paymentRefund.markAsSucceeded(REFUND_REFERENCE);
        var refundResult = createRefundResult(RefundStatus.FAILED);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(paymentRefundRepository.save(paymentRefund)).thenReturn(paymentRefund);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(paymentRefund.getStatus());
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefund.getId());
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getFailureReason()).isEqualTo("declined");
        verify(paymentRefundRepository).save(paymentRefund);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void transitionRefundState_WhenDelayedReferenceDiffers_ShouldRejectBeforeIgnoringStatus(
            RefundStatus receivedStatus) {
        paymentRefund.markAsSucceeded(REFUND_REFERENCE);
        var refundResult = new RefundProviderResult(receivedStatus, "another-refund", PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund reference does not match the registered reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void transitionRefundState_WhenDelayedAmountDiffers_ShouldRejectBeforeIgnoringStatus(RefundStatus receivedStatus) {
        paymentRefund.markAsSucceeded(REFUND_REFERENCE);
        var refundResult = new RefundProviderResult(receivedStatus, REFUND_REFERENCE, PAYMENT_REFERENCE,
                new BigDecimal("0.01"), Currency.MXN, null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund amount or currency does not match the registered refund.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenResultIsNull_ShouldRejectBeforeReadingDatabase() {
        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(null, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(NullPointerException.class)
                .hasMessage("Refund provider result is required.");
        verifyNoInteractions(paymentRefundRepository);
    }

    private PaymentRefundEntity createRefundEntity(PaymentProvider provider) {
        var paymentAttempt = PaymentAttemptEntity.builder()
                .id(UUID.randomUUID())
                .orderId(UUID.randomUUID())
                .provider(provider)
                .providerRef(PAYMENT_REFERENCE)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .status(PaymentStatus.SUCCEEDED)
                .build();
        return PaymentRefundEntity.builder()
                .id(paymentRefundId)
                .paymentAttempt(paymentAttempt)
                .idempotencyKey("refund-operation")
                .build();
    }

    private RefundProviderResult createRefundResult(RefundStatus status) {
        return new RefundProviderResult(status, REFUND_REFERENCE, PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, "declined");
    }
}
