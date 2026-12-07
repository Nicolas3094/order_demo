package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundReason;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

class PaymentRefundEntityTest {

    private static final String PROVIDER_REFUND_ID = "re_refund";
    private static final String FAILURE_REASON = "Bank rejected the refund.";

    @Test
    void builder_WhenPaymentSucceeded_ShouldCopyOriginalPaymentDetailsAndCreateRefund() {
        var paymentAttempt = createSucceededPayment();
        UUID refundId = UUID.randomUUID();

        var paymentRefund = PaymentRefundEntity.builder()
                .id(refundId)
                .paymentAttempt(paymentAttempt)
                .idempotencyKey("refund-key")
                .reason(RefundReason.REQUESTED_BY_CUSTOMER)
                .build();

        assertThat(paymentRefund.getId()).isEqualTo(refundId);
        assertThat(paymentRefund.getPaymentAttempt()).isSameAs(paymentAttempt);
        assertThat(paymentRefund.getProvider()).isEqualTo(paymentAttempt.getProvider());
        assertThat(paymentRefund.getProviderPaymentRef()).isEqualTo(paymentAttempt.getProviderRef());
        assertThat(paymentRefund.getAmount()).isEqualTo(new BigDecimal("246.00"));
        assertThat(paymentRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(paymentRefund.getIdempotencyKey()).isEqualTo("refund-key");
        assertThat(paymentRefund.getReason()).isEqualTo(RefundReason.REQUESTED_BY_CUSTOMER);
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void builder_WhenOptionalPropertiesAreOmitted_ShouldLeaveThemUnset() {
        var paymentAttempt = createSucceededPayment();

        var paymentRefund = createRefundBuilder(paymentAttempt).build();

        assertThat(paymentRefund.getId()).isNull();
        assertThat(paymentRefund.getReason()).isNull();
        assertThat(paymentRefund.getCreatedAt()).isNull();
        assertThat(paymentRefund.getUpdatedAt()).isNull();
        assertThat(paymentRefund.getVersion()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "SUCCEEDED")
    void builder_WhenPaymentDidNotSucceed_ShouldRejectRefund(PaymentStatus paymentStatus) {
        var paymentAttempt = createPaymentBuilder().status(paymentStatus).build();

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> createRefundBuilder(paymentAttempt).build());

        assertThat(invalidPaymentStateException).hasMessage("Only succeeded payments can be refunded.");
    }

    @Test
    void builder_WhenPaymentHasNotBeenPersisted_ShouldRejectRefund() {
        var paymentAttempt = PaymentAttemptEntity.builder()
                .orderId(UUID.randomUUID()).status(PaymentStatus.SUCCEEDED).build();

        var nullPointerException = assertThrows(NullPointerException.class,
                () -> createRefundBuilder(paymentAttempt).build());

        assertThat(nullPointerException).hasMessage("Payment attempt must be persisted before creating a refund.");
    }

    @Test
    void builder_WhenPaymentHasNoProvider_ShouldRejectRefund() {
        var paymentAttempt = createPaymentBuilder().provider(PaymentProvider.NONE).build();

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> createRefundBuilder(paymentAttempt).build());

        assertThat(invalidPaymentStateException).hasMessage("A payment without a provider cannot be refunded.");
    }

    @Test
    void builder_WhenPaymentIsMissing_ShouldRejectRefund() {
        var paymentRefundBuilder = PaymentRefundEntity.builder().idempotencyKey("refund-key");

        var nullPointerException = assertThrows(NullPointerException.class, paymentRefundBuilder::build);

        assertThat(nullPointerException).hasMessage("Payment attempt is required.");
    }

    @Test
    void builder_WhenIdempotencyKeyIsMissing_ShouldRejectRefund() {
        var paymentRefundBuilder = PaymentRefundEntity.builder().paymentAttempt(createSucceededPayment());

        var nullPointerException = assertThrows(NullPointerException.class, paymentRefundBuilder::build);

        assertThat(nullPointerException).hasMessage("Idempotency key is required.");
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t" })
    void builder_WhenIdempotencyKeyIsBlank_ShouldRejectRefund(String idempotencyKey) {
        var paymentRefundBuilder = createRefundBuilder(createSucceededPayment());

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> paymentRefundBuilder.idempotencyKey(idempotencyKey));

        assertThat(illegalArgumentException).hasMessage("Idempotency key must contain between 1 and 64 characters.");
    }

    @Test
    void builder_WhenIdempotencyKeyExceedsMaximumLength_ShouldRejectRefund() {
        var paymentRefundBuilder = createRefundBuilder(createSucceededPayment());
        String idempotencyKey = "a".repeat(65);

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> paymentRefundBuilder.idempotencyKey(idempotencyKey));

        assertThat(illegalArgumentException).hasMessage("Idempotency key must contain between 1 and 64 characters.");
    }

    @Test
    void builder_WhenIdempotencyKeyHasMaximumLength_ShouldAcceptRefund() {
        var paymentRefundBuilder = createRefundBuilder(createSucceededPayment());
        String idempotencyKey = "a".repeat(64);

        var paymentRefund = paymentRefundBuilder.idempotencyKey(idempotencyKey).build();

        assertThat(paymentRefund.getIdempotencyKey()).isEqualTo(idempotencyKey);
    }

    @ParameterizedTest
    @ValueSource(strings = { "0.001", "123.456" })
    void builder_WhenAmountNeedsRounding_ShouldRejectRefund(String amount) {
        var paymentAttempt = createPaymentBuilder().amount(new BigDecimal(amount)).build();

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> createRefundBuilder(paymentAttempt).build());

        assertThat(illegalArgumentException).hasMessage("Refund amount must have at most two decimal places.");
    }

    @ParameterizedTest
    @ValueSource(strings = { "1", "1.2", "1.2300" })
    void builder_WhenAmountCanBeRepresentedExactly_ShouldStoreTwoDecimalPlaces(String amount) {
        var paymentAttempt = createPaymentBuilder().amount(new BigDecimal(amount)).build();

        var paymentRefund = createRefundBuilder(paymentAttempt).build();

        assertThat(paymentRefund.getAmount()).isEqualByComparingTo(amount);
        assertThat(paymentRefund.getAmount().scale()).isEqualTo(2);
    }

    @Test
    void builder_WhenAmountExceedsSupportedPrecision_ShouldRejectRefund() {
        var paymentAttempt = createPaymentBuilder().amount(new BigDecimal("9".repeat(37))).build();

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> createRefundBuilder(paymentAttempt).build());

        assertThat(illegalArgumentException).hasMessage("Refund amount exceeds the supported precision.");
    }

    @Test
    void builder_WhenProviderPaymentReferenceIsTooLong_ShouldRejectRefund() {
        var paymentAttempt = createPaymentBuilder().providerRef("p".repeat(256)).build();

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> createRefundBuilder(paymentAttempt).build());

        assertThat(illegalArgumentException)
                .hasMessage("Provider payment reference must contain between 1 and 255 characters.");
    }

    @Test
    void markAsPending_WhenRefundIsCreated_ShouldRecordProviderReferenceAndStatus() {
        var paymentRefund = createRefund();

        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void markAsPending_WhenNotificationIsRepeated_ShouldKeepSameResult() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsPending_WhenProviderReferenceDiffers_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsPending("re_other"));

        assertThat(invalidPaymentStateException).hasMessage("Refund has a different provider reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsPending_WhenRefundIsFailed_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsPending(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to pending.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsPending_WhenRefundIsCancelled_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsPending(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to pending.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsPending_WhenRefundIsSucceeded_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsPending(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to pending.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsRequiresAction_WhenRefundIsCreated_ShouldRecordProviderReferenceAndStatus() {
        var paymentRefund = createRefund();

        paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.REQUIRES_ACTION);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void markAsRequiresAction_WhenNotificationIsRepeated_ShouldKeepSameResult() {
        var paymentRefund = createRefund();
        paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);

        paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.REQUIRES_ACTION);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsRequiresAction_WhenProviderReferenceDiffers_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsRequiresAction("re_other"));

        assertThat(invalidPaymentStateException).hasMessage("Refund has a different provider reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsRequiresAction_WhenRefundIsFailed_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to requires_action.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsRequiresAction_WhenRefundIsCancelled_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to requires_action.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsRequiresAction_WhenRefundIsSucceeded_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to requires_action.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsSucceeded_WhenRefundIsCreated_ShouldRecordProviderReferenceAndStatus() {
        var paymentRefund = createRefund();

        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void markAsSucceeded_WhenNotificationIsRepeated_ShouldKeepSameResult() {
        var paymentRefund = createRefund();
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsSucceeded_WhenProviderReferenceDiffers_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsSucceeded("re_other"));

        assertThat(invalidPaymentStateException).hasMessage("Refund has a different provider reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsSucceeded_WhenRefundIsFailed_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to succeeded.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsSucceeded_WhenRefundIsCancelled_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to succeeded.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsCancelled_WhenRefundIsCreated_ShouldRecordProviderReferenceAndStatus() {
        var paymentRefund = createRefund();

        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void markAsCancelled_WhenNotificationIsRepeated_ShouldKeepSameResult() {
        var paymentRefund = createRefund();
        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsCancelled_WhenProviderReferenceDiffers_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsCancelled("re_other"));

        assertThat(invalidPaymentStateException).hasMessage("Refund has a different provider reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsCancelled_WhenRefundIsFailed_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsCancelled(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to canceled.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsCancelled_WhenRefundIsSucceeded_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsCancelled(PROVIDER_REFUND_ID));

        assertThat(invalidPaymentStateException).hasMessage("Closed refunds cannot change to canceled.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
    }

    @Test
    void markAsPending_WhenRefundRequiresAction_ShouldReturnToPending() {
        var paymentRefund = createRefund();
        paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);

        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
    }

    @Test
    void markAsRequiresAction_WhenRefundIsPending_ShouldRequireAction() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.REQUIRES_ACTION);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t" })
    void markAsPending_WhenProviderReferenceIsBlank_ShouldRejectWithoutChangingRefund(String providerRefundId) {
        var paymentRefund = createRefund();

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> paymentRefund.markAsPending(providerRefundId));

        assertThat(illegalArgumentException)
                .hasMessage("Provider refund ID must contain between 1 and 255 characters.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
    }

    @Test
    void markAsPending_WhenProviderReferenceIsNull_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();

        var nullPointerException = assertThrows(NullPointerException.class,
                () -> paymentRefund.markAsPending(null));

        assertThat(nullPointerException).hasMessage("Provider refund ID is required.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
    }

    @Test
    void markAsPending_WhenProviderReferenceIsTooLong_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        String providerRefundId = "r".repeat(256);

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> paymentRefund.markAsPending(providerRefundId));

        assertThat(illegalArgumentException)
                .hasMessage("Provider refund ID must contain between 1 and 255 characters.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
    }

    @Test
    void markAsFailed_WhenRefundIsCreated_ShouldRecordFailure() {
        var paymentRefund = createRefund();

        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @Test
    void markAsFailed_WhenBankReturnsSucceededRefund_ShouldRecordConfirmedFailure() {
        var paymentRefund = createRefund();
        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @Test
    void markAsFailed_WhenNotificationIsRepeated_ShouldKeepSameFailure() {
        var paymentRefund = createRefund();
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @Test
    void markAsFailed_WhenRepeatedFailureReasonDiffers_ShouldRejectWithoutChangingFailure() {
        var paymentRefund = createRefund();
        paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsFailed(PROVIDER_REFUND_ID, "Another reason"));

        assertThat(invalidPaymentStateException).hasMessage("Failed refund has a different failure reason.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(paymentRefund.getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @Test
    void markAsFailed_WhenRefundIsCancelled_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON));

        assertThat(invalidPaymentStateException).hasMessage("Cancelled refunds cannot be marked as failed.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void markAsFailed_WhenProviderReferenceDiffers_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        paymentRefund.markAsPending(PROVIDER_REFUND_ID);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentRefund.markAsFailed("re_other", FAILURE_REASON));

        assertThat(invalidPaymentStateException).hasMessage("Refund has a different provider reference.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(paymentRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t" })
    void markAsFailed_WhenFailureReasonIsBlank_ShouldRejectWithoutChangingRefund(String failureReason) {
        var paymentRefund = createRefund();

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> paymentRefund.markAsFailed(PROVIDER_REFUND_ID, failureReason));

        assertThat(illegalArgumentException)
                .hasMessage("Refund failure reason must contain between 1 and 500 characters.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void markAsFailed_WhenFailureReasonIsTooLong_ShouldRejectWithoutChangingRefund() {
        var paymentRefund = createRefund();
        String failureReason = "f".repeat(501);

        var illegalArgumentException = assertThrows(IllegalArgumentException.class,
                () -> paymentRefund.markAsFailed(PROVIDER_REFUND_ID, failureReason));

        assertThat(illegalArgumentException)
                .hasMessage("Refund failure reason must contain between 1 and 500 characters.");
        assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(paymentRefund.getProviderRefundId()).isNull();
        assertThat(paymentRefund.getFailureReason()).isNull();
    }

    @Test
    void equals_WhenRefundsHaveSameId_ShouldIgnoreDifferentBusinessProperties() {
        UUID refundId = UUID.randomUUID();
        var firstRefund = createRefundBuilder(createSucceededPayment()).id(refundId).build();
        var secondRefund = createRefundBuilder(createSucceededPayment()).id(refundId).build();
        secondRefund.markAsPending(PROVIDER_REFUND_ID);

        boolean refundsAreEqual = firstRefund.equals(secondRefund);

        assertThat(refundsAreEqual).isTrue();
        assertThat(secondRefund).isEqualTo(firstRefund);
        assertThat(firstRefund.hashCode()).isEqualTo(secondRefund.hashCode());
    }

    @Test
    void equals_WhenRefundIdsDiffer_ShouldNotBeEqual() {
        var firstRefund = createRefundBuilder(createSucceededPayment()).id(UUID.randomUUID()).build();
        var secondRefund = createRefundBuilder(createSucceededPayment()).id(UUID.randomUUID()).build();

        boolean refundsAreEqual = firstRefund.equals(secondRefund);

        assertThat(refundsAreEqual).isFalse();
    }

    @Test
    void equals_WhenBothRefundsAreTransient_ShouldNotBeEqual() {
        var firstRefund = createRefund();
        var secondRefund = createRefund();

        boolean refundsAreEqual = firstRefund.equals(secondRefund);

        assertThat(refundsAreEqual).isFalse();
    }

    @Test
    void equals_WhenComparingSameTransientRefund_ShouldBeEqual() {
        var paymentRefund = createRefund();

        boolean refundsAreEqual = paymentRefund.equals(paymentRefund);

        assertThat(refundsAreEqual).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    void equals_WhenOtherObjectIsNullOrAnotherType_ShouldNotBeEqual(String otherObject) {
        var paymentRefund = createRefund();

        boolean refundsAreEqual = paymentRefund.equals(otherObject);

        assertThat(refundsAreEqual).isFalse();
    }

    @Test
    void hashCode_WhenRefundStateChanges_ShouldRemainStable() {
        var paymentRefund = createRefund();
        int originalHashCode = paymentRefund.hashCode();

        paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);

        assertThat(paymentRefund.hashCode()).isEqualTo(originalHashCode);
    }

    private PaymentRefundEntity createRefund() {
        return createRefundBuilder(createSucceededPayment()).build();
    }

    private PaymentRefundEntity.Builder createRefundBuilder(PaymentAttemptEntity paymentAttempt) {
        return PaymentRefundEntity.builder()
                .paymentAttempt(paymentAttempt)
                .idempotencyKey("refund-key");
    }

    private PaymentAttemptEntity createSucceededPayment() {
        return createPaymentBuilder().build();
    }

    private PaymentAttemptEntity.Builder createPaymentBuilder() {
        return PaymentAttemptEntity.builder()
                .id(UUID.randomUUID())
                .orderId(UUID.randomUUID())
                .provider(PaymentProvider.STRIPE)
                .providerRef("pi_original_payment")
                .status(PaymentStatus.SUCCEEDED)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN);
    }
}
