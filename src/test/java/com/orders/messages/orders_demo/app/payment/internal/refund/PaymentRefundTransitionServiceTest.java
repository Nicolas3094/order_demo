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
import org.junit.jupiter.params.provider.CsvSource;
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
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.stripe.model.Refund;

@ExtendWith(MockitoExtension.class)
class PaymentRefundTransitionServiceTest {
    private static final String PAYMENT_INTENT_ID = "pi_original_payment";
    private static final String PROVIDER_REFUND_ID = "re_confirmed_refund";

    @Mock
    private PaymentRefundRepository paymentRefundRepository;
    @Mock
    private StripeAmountConverter stripeAmountConverter;
    @InjectMocks
    private PaymentRefundTransitionService paymentRefundTransitionService;

    private UUID paymentRefundId;
    private PaymentRefundEntity paymentRefund;

    @BeforeEach
    void setUp() {
        paymentRefundId = UUID.randomUUID();
        var paymentAttempt = PaymentAttemptEntity.builder()
                .id(UUID.randomUUID())
                .orderId(UUID.randomUUID())
                .provider(PaymentProvider.STRIPE)
                .providerRef(PAYMENT_INTENT_ID)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .status(PaymentStatus.SUCCEEDED)
                .build();
        paymentRefund = PaymentRefundEntity.builder()
                .id(paymentRefundId)
                .paymentAttempt(paymentAttempt)
                .idempotencyKey("refund-operation")
                .build();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void transitionRefundState_WhenIdIsMissingOrBlank_ShouldRejectPayloadWithoutChanges(String providerRefundId) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setId(providerRefundId);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund ID is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(stripeAmountConverter);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void transitionRefundState_WhenPaymentIntentIsMissingOrBlank_ShouldRejectPayloadWithoutChanges(
            String paymentIntentId) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setPaymentIntent(paymentIntentId);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund payment intent is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(stripeAmountConverter);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void transitionRefundState_WhenCurrencyIsMissingOrBlank_ShouldRejectPayloadWithoutChanges(String currency) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setCurrency(currency);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund currency is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(stripeAmountConverter);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void transitionRefundState_WhenStatusIsMissingOrBlank_ShouldRejectPayloadWithoutChanges(String status) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(status);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund status is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(stripeAmountConverter);
    }

    @Test
    void transitionRefundState_WhenAmountIsMissing_ShouldRejectPayloadWithoutChanges() {
        var stripeRefund = createStripeRefund();
        stripeRefund.setAmount(null);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund amount is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(stripeAmountConverter);
    }

    @ParameterizedTest
    @CsvSource({ "pending,PENDING", "requires_action,REQUIRES_ACTION", "succeeded,SUCCEEDED",
            "failed,FAILED", "canceled,CANCELLED" })
    void transitionRefundState_WhenRequiredFieldsMatch_ShouldAssociateProviderReferenceAndApplyStatus(
            String stripeStatus, RefundStatus expectedStatus) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(stripeStatus);
        stripeRefund.setCurrency("MxN");
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        assertThat(paymentRefund.getStatus()).isEqualTo(expectedStatus);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        verify(paymentRefundRepository).save(paymentRefund);
    }

    @Test
    void transitionRefundState_WhenOriginalPaymentReferenceDiffers_ShouldRejectStateInsteadOfPayload() {
        var stripeRefund = createStripeRefund();
        stripeRefund.setPaymentIntent("pi_another_payment");
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment intent does not match.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
        verifyNoInteractions(stripeAmountConverter);
    }

    @ParameterizedTest
    @ValueSource(longs = { 0L, 24599L, 24601L })
    void transitionRefundState_WhenAmountDiffers_ShouldRejectStateInsteadOfPayload(long amount) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setAmount(amount);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund attempt does not match with registered amount and/or currency.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenCurrencyDiffers_ShouldRejectStateInsteadOfPayload() {
        var stripeRefund = createStripeRefund();
        stripeRefund.setCurrency("usd");
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund attempt does not match with registered amount and/or currency.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenStoredProviderReferenceDiffers_ShouldRejectWithoutReplacingIt() {
        var stripeRefund = createStripeRefund();
        paymentRefund.markAsPending("re_another_refund");
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund reference does not match with registered one.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo("re_another_refund");
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenRefundDoesNotExist_ShouldRejectWithoutApplyingResult() {
        var stripeRefund = createStripeRefund();
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.empty());

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(PaymentRefundNotFoundException.class);
        verifyNoInteractions(stripeAmountConverter);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void transitionRefundState_WhenSucceededRefundReceivesDelayedStatus_ShouldKeepSuccessWithoutSaving(
            String delayedStatus) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(delayedStatus);
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    @Test
    void transitionRefundState_WhenSuccessIsRepeated_ShouldKeepSameRefundResult() {
        var stripeRefund = createStripeRefund();
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void transitionRefundState_WhenSucceededRefundLaterFails_ShouldApplyConfirmedBankFailure() {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus("failed");
        stripeRefund.setFailureReason("declined");
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getFailureReason()).isEqualTo("declined");
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        verify(paymentRefundRepository).save(paymentRefund);
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void transitionRefundState_WhenDelayedEventHasDifferentReference_ShouldRejectBeforeIgnoringStatus(
            String delayedStatus) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(delayedStatus);
        stripeRefund.setId("re_another_refund");
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund reference does not match with registered one.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        verify(paymentRefundRepository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void transitionRefundState_WhenDelayedEventHasDifferentAmount_ShouldRejectBeforeIgnoringStatus(
            String delayedStatus) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(delayedStatus);
        stripeRefund.setAmount(1L);
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        when(paymentRefundRepository.findByIdForUpdate(paymentRefundId)).thenReturn(Optional.of(paymentRefund));
        when(stripeAmountConverter.toMinorUnits(paymentRefund.getAmount(), Currency.MXN)).thenReturn(24600L);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund attempt does not match with registered amount and/or currency.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getFailureReason()).isNull();
        verify(paymentRefundRepository, never()).save(any());
    }

    private Refund createStripeRefund() {
        var stripeRefund = new Refund();
        stripeRefund.setId(PROVIDER_REFUND_ID);
        stripeRefund.setPaymentIntent(PAYMENT_INTENT_ID);
        stripeRefund.setAmount(24600L);
        stripeRefund.setCurrency("mxn");
        stripeRefund.setStatus("succeeded");
        stripeRefund.setFailureReason("declined");
        return stripeRefund;
    }
}
