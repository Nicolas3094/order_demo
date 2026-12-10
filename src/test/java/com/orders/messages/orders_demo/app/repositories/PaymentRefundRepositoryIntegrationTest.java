package com.orders.messages.orders_demo.app.repositories;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundEntity;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRepository;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PaymentRefundRepositoryIntegrationTest extends PostgresContainer {
    private static final Instant DEADLINE = Instant.parse("2030-01-01T11:45:00Z");
    private static final UUID FIRST_REFUND_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID SECOND_REFUND_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID THIRD_REFUND_ID = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID FOURTH_REFUND_ID = UUID.fromString("00000000-0000-0000-0000-000000000004");
    private static final UUID FIFTH_REFUND_ID = UUID.fromString("00000000-0000-0000-0000-000000000005");

    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private EntityManager entityManager;

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "PENDING", "REQUIRES_ACTION" })
    void shouldIncludeEachUnresolvedRefundStateBeforeDeadline(RefundStatus refundStatus) {
        UUID refundId = persistRefund(refundStatus, DEADLINE.minusSeconds(1));
        persistRefund(RefundStatus.SUCCEEDED, DEADLINE.minusSeconds(60));
        persistRefund(RefundStatus.PENDING, DEADLINE.plusSeconds(1));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).containsExactly(refundId);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void shouldExcludeClosedRefundsEvenWhenOlderThanDeadline(RefundStatus refundStatus) {
        UUID refundId = persistRefund(refundStatus, DEADLINE.minusSeconds(60));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).isEmpty();
        assertThat(paymentRefundRepository.findById(refundId)).isPresent();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "PENDING", "REQUIRES_ACTION" })
    void shouldIncludeEachUnresolvedRefundStateAtExactDeadline(RefundStatus refundStatus) {
        UUID refundId = persistRefund(refundStatus, DEADLINE);
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).containsExactly(refundId);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "PENDING", "REQUIRES_ACTION" })
    void shouldExcludeEachUnresolvedRefundStateUpdatedAfterDeadline(RefundStatus refundStatus) {
        UUID refundId = persistRefund(refundStatus, DEADLINE.plusNanos(1000));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).isEmpty();
        assertThat(paymentRefundRepository.findById(refundId)).isPresent();
    }

    @Test
    void shouldReturnIdsInAscendingOrderWhenCursorIsNull() {
        persistRefund(THIRD_REFUND_ID, RefundStatus.REQUIRES_ACTION, DEADLINE.minusSeconds(1));
        persistRefund(FIRST_REFUND_ID, RefundStatus.CREATED, DEADLINE.minusSeconds(1));
        persistRefund(SECOND_REFUND_ID, RefundStatus.PENDING, DEADLINE.minusSeconds(1));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).containsExactly(FIRST_REFUND_ID, SECOND_REFUND_ID, THIRD_REFUND_ID);
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2 })
    void shouldLimitResultsToRequestedBatchSize(int batchSize) {
        persistRefund(THIRD_REFUND_ID, RefundStatus.REQUIRES_ACTION, DEADLINE.minusSeconds(1));
        persistRefund(FIRST_REFUND_ID, RefundStatus.CREATED, DEADLINE.minusSeconds(1));
        persistRefund(SECOND_REFUND_ID, RefundStatus.PENDING, DEADLINE.minusSeconds(1));
        var expectedRefundIds = List.of(FIRST_REFUND_ID, SECOND_REFUND_ID, THIRD_REFUND_ID);
        var pageable = PageRequest.of(0, batchSize);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).hasSize(batchSize)
                .containsExactlyElementsOf(expectedRefundIds.subList(0, batchSize));
    }

    @Test
    void shouldExcludeCursorAndEverySmallerId() {
        persistRefund(FIRST_REFUND_ID, RefundStatus.CREATED, DEADLINE.minusSeconds(1));
        persistRefund(SECOND_REFUND_ID, RefundStatus.PENDING, DEADLINE.minusSeconds(1));
        persistRefund(THIRD_REFUND_ID, RefundStatus.REQUIRES_ACTION, DEADLINE.minusSeconds(1));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                DEADLINE, SECOND_REFUND_ID, pageable);

        assertThat(pendingRefundIds).containsExactly(THIRD_REFUND_ID);
    }

    @Test
    void shouldContinueAfterCursorEvenWhenCursorDoesNotExistInDatabase() {
        persistRefund(FIRST_REFUND_ID, RefundStatus.CREATED, DEADLINE.minusSeconds(1));
        persistRefund(THIRD_REFUND_ID, RefundStatus.REQUIRES_ACTION, DEADLINE.minusSeconds(1));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                DEADLINE, SECOND_REFUND_ID, pageable);

        assertThat(pendingRefundIds).containsExactly(THIRD_REFUND_ID);
    }

    @Test
    void shouldReadNextBatchWithoutRepeatingIdsAndSkipIneligibleRows() {
        persistRefund(FIRST_REFUND_ID, RefundStatus.CREATED, DEADLINE.minusSeconds(1));
        persistRefund(SECOND_REFUND_ID, RefundStatus.SUCCEEDED, DEADLINE.minusSeconds(1));
        persistRefund(THIRD_REFUND_ID, RefundStatus.PENDING, DEADLINE.plusSeconds(1));
        persistRefund(FOURTH_REFUND_ID, RefundStatus.PENDING, DEADLINE.minusSeconds(1));
        persistRefund(FIFTH_REFUND_ID, RefundStatus.REQUIRES_ACTION, DEADLINE.minusSeconds(1));
        var pageable = PageRequest.of(0, 2);

        var firstBatch = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);
        var secondBatch = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                DEADLINE, firstBatch.getLast(), pageable);
        var finalBatch = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                DEADLINE, secondBatch.getLast(), pageable);

        assertThat(firstBatch).containsExactly(FIRST_REFUND_ID, FOURTH_REFUND_ID);
        assertThat(secondBatch).containsExactly(FIFTH_REFUND_ID).doesNotContainAnyElementsOf(firstBatch);
        assertThat(finalBatch).isEmpty();
    }

    @Test
    void shouldReturnEmptyWhenCursorIsAfterEveryEligibleRefund() {
        persistRefund(FIRST_REFUND_ID, RefundStatus.PENDING, DEADLINE.minusSeconds(1));
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                DEADLINE, THIRD_REFUND_ID, pageable);

        assertThat(pendingRefundIds).isEmpty();
    }

    @Test
    void shouldOrderUuidValuesUsingPostgreSqlOrderingAcrossSignedBoundary() {
        UUID lowerRefundId = UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff");
        UUID higherRefundId = UUID.fromString("80000000-0000-0000-0000-000000000000");
        persistRefund(higherRefundId, RefundStatus.PENDING, DEADLINE.minusSeconds(1));
        persistRefund(lowerRefundId, RefundStatus.CREATED, DEADLINE.minusSeconds(1));
        var pageable = PageRequest.of(0, 1);

        var firstBatch = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);
        var secondBatch = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                DEADLINE, firstBatch.getLast(), pageable);

        assertThat(firstBatch).containsExactly(lowerRefundId);
        assertThat(secondBatch).containsExactly(higherRefundId);
    }

    @Test
    void shouldReturnEmptyWhenNoRefundsExist() {
        var pageable = PageRequest.of(0, 10);

        var pendingRefundIds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(DEADLINE, null, pageable);

        assertThat(pendingRefundIds).isEmpty();
    }

    private UUID persistRefund(RefundStatus refundStatus, Instant updatedAt) {
        return persistRefund(UUID.randomUUID(), refundStatus, updatedAt);
    }

    private UUID persistRefund(UUID refundId, RefundStatus refundStatus, Instant updatedAt) {
        var paymentAttempt = paymentAttemptRepository.saveAndFlush(PaymentAttemptEntity.builder()
                .orderId(UUID.randomUUID())
                .provider(PaymentProvider.STRIPE)
                .providerRef("pi_" + UUID.randomUUID())
                .status(PaymentStatus.SUCCEEDED)
                .idempotencyKey(UUID.randomUUID().toString())
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .build());
        var paymentRefund = PaymentRefundEntity.builder()
                .paymentAttempt(paymentAttempt)
                .idempotencyKey(UUID.randomUUID().toString())
                .build();
        String providerRefundId = "re_" + UUID.randomUUID();
        switch (refundStatus) {
            case CREATED -> {
            }
            case PENDING -> paymentRefund.markAsPending(providerRefundId);
            case REQUIRES_ACTION -> paymentRefund.markAsRequiresAction(providerRefundId);
            case SUCCEEDED -> paymentRefund.markAsSucceeded(providerRefundId);
            case FAILED -> paymentRefund.markAsFailed(providerRefundId, "declined");
            case CANCELLED -> paymentRefund.markAsCancelled(providerRefundId);
            default -> throw new IllegalArgumentException("Unsupported refund status for test data.");
        }
        UUID generatedRefundId = paymentRefundRepository.saveAndFlush(paymentRefund).getId();
        entityManager.createQuery("""
                update PaymentRefundEntity refund
                set refund.id = :refundId, refund.updatedAt = :updatedAt
                where refund.id = :generatedRefundId
                """)
                .setParameter("refundId", refundId)
                .setParameter("updatedAt", updatedAt)
                .setParameter("generatedRefundId", generatedRefundId)
                .executeUpdate();
        entityManager.clear();
        return refundId;
    }
}
