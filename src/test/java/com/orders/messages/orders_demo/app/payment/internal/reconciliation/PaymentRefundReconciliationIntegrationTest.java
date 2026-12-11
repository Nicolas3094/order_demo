package com.orders.messages.orders_demo.app.payment.internal.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.hibernate.Hibernate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundEntity;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRepository;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.persistence.EntityManager;

@Timeout(30)
@SpringBootTest
@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000",
        "payments.refund-reconciliation.initial-delay=3600000",
        "payments.refund-reconciliation.processing-timeout=PT15M",
        "payments.refund-reconciliation.recovery-window=PT23H",
        "payments.refund-reconciliation.batch-size=2"
})
class PaymentRefundReconciliationIntegrationTest extends PostgresContainer {
    private static final Instant EVALUATION_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final Duration DUE_AGE = Duration.ofMinutes(16);
    private static final String REFUNDS_PATH = "/v1/refunds";

    @Autowired
    private PaymentRefundReconciliationJob paymentRefundReconciliationJob;
    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private StripeHttpStub stripeStub;
    @MockitoBean
    private Clock clock;

    private final List<UUID> refundIds = new ArrayList<>();
    private final List<UUID> paymentIds = new ArrayList<>();
    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        when(clock.instant()).thenReturn(EVALUATION_TIME);
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            refundIds.reversed().forEach(paymentRefundRepository::deleteById);
            paymentRefundRepository.flush();
            paymentIds.reversed().forEach(paymentAttemptRepository::deleteById);
            paymentAttemptRepository.flush();
            orderIds.reversed().forEach(orderRepository::deleteById);
            orderRepository.flush();
            customerIds.reversed().forEach(customerRepository::deleteById);
        });
        refundIds.clear();
        paymentIds.clear();
        orderIds.clear();
        customerIds.clear();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void shouldConfirmSucceededRefundAndMarkOrderRefundedWhenWebhookWasNotReceived(RefundStatus initialStatus) {
        UUID refundId = persistRefundFlow(initialStatus, DUE_AGE);
        var refund = readRefund(refundId);
        respondToLookup(
                refund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                refund.getProviderPaymentRef(),
                refund.getId());

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertOnlyLookupWasSent(persistedRefund.getProviderRefundId());
        assertOriginalPaymentAndRefundedOrder(persistedRefund.getPaymentAttempt().getId(),
                persistedRefund.getPaymentAttempt().getOrderId());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "FAILED", "CANCELLED" })
    void shouldPersistFailedOrCancelledProviderResult(RefundStatus providerStatus) {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refund = readRefund(refundId);
        respondToLookup(
                refund.getProviderRefundId(),
                providerStatus,
                refund.getProviderPaymentRef(),
                refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(providerStatus);
        assertOnlyLookupWasSent(refund.getProviderRefundId());
        assertOriginalPaymentAndOrderUnchanged(
                refund.getPaymentAttempt().getId(), refund.getPaymentAttempt().getOrderId());
    }

    @Test
    void shouldPersistBankFailureReasonReturnedByStripe() {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refund = readRefund(refundId);
        respondToLookup(
                refund.getProviderRefundId(),
                RefundStatus.FAILED,
                refund.getProviderPaymentRef(),
                refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(persistedRefund.getFailureReason()).isEqualTo("declined");
        assertOriginalPaymentAndOrderUnchanged(
                refund.getPaymentAttempt().getId(), refund.getPaymentAttempt().getOrderId());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void shouldPreserveUnresolvedRefundWhenStripeHasNotFinished(RefundStatus providerStatus) {
        UUID refundId = persistRefundFlow(providerStatus, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);
        respondToLookup(
                refundBeforeLookup.getProviderRefundId(),
                providerStatus,
                refundBeforeLookup.getProviderPaymentRef(),
                refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        assertOnlyLookupWasSent(refundBeforeLookup.getProviderRefundId());
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldSkipRecentlyUpdatedRefund() {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, Duration.ofMinutes(14));
        var refundBeforeLookup = readRefund(refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldIncludeRefundAtExactProcessingTimeout() {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, Duration.ofMinutes(15));
        var refund = readRefund(refundId);
        respondToLookup(
                refund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                refund.getProviderPaymentRef(),
                refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertOnlyLookupWasSent(refund.getProviderRefundId());
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void shouldSkipClosedRefunds(RefundStatus closedStatus) {
        UUID refundId = persistRefundFlow(closedStatus, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @ParameterizedTest
    @ValueSource(ints = { 400, 404, 429, 500 })
    void shouldPreserveRefundWhenStripeLookupFails(int httpStatus) {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);
        stripeStub.respondTo("GET", lookupPath(refundBeforeLookup.getProviderRefundId()), httpStatus,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Lookup unavailable.\"}}");

        paymentRefundReconciliationJob.reconcileRefunds();

        assertOnlyLookupWasSent(refundBeforeLookup.getProviderRefundId());
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldPreserveRefundWhenStripeConnectionIsLost() {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);
        stripeStub.disconnectOn("GET", lookupPath(refundBeforeLookup.getProviderRefundId()));

        paymentRefundReconciliationJob.reconcileRefunds();

        assertThat(stripeStub.receivedRequests()).isNotEmpty()
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldPreserveRefundWhenProviderStatusIsUnknown() {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);
        stripeStub.respondTo("GET", lookupPath(refundBeforeLookup.getProviderRefundId()), 200,
                refundJson(refundBeforeLookup.getProviderRefundId(), RefundStatus.UNKNOWN,
                        refundBeforeLookup.getProviderPaymentRef(),
                        refundId));

        paymentRefundReconciliationJob.reconcileRefunds();

        assertOnlyLookupWasSent(refundBeforeLookup.getProviderRefundId());
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @ParameterizedTest
    @ValueSource(strings = { "id", "payment_intent", "amount", "currency" })
    void shouldRejectProviderResponseWithMissingRequiredFields(String field) throws Exception {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);
        var refundPayload = new ObjectMapper()
                .readTree(refundJson(
                        refundBeforeLookup.getProviderRefundId(),
                        RefundStatus.SUCCEEDED,
                        refundBeforeLookup.getProviderPaymentRef(),
                        refundId));
        var refundObject = (ObjectNode) refundPayload;
        refundObject.remove(field);
        stripeStub.respondTo("GET", lookupPath(refundBeforeLookup.getProviderRefundId()), 200, refundObject.toString());

        paymentRefundReconciliationJob.reconcileRefunds();

        assertOnlyLookupWasSent(refundBeforeLookup.getProviderRefundId());
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldContinueCheckingOtherRefundsAfterOneLookupFails() {
        UUID firstRefundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var firstRefund = readRefund(firstRefundId);
        UUID secondRefundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var secondRefund = readRefund(secondRefundId);
        stripeStub.respondTo("GET", lookupPath(firstRefund.getProviderRefundId()), 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Lookup failed.\"}}");
        respondToLookup(
                secondRefund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                secondRefund.getProviderPaymentRef(),
                secondRefundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedSecondRefund = readRefund(secondRefundId);
        var persistedFirstRefund = readRefund(firstRefundId);
        assertThat(persistedSecondRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedFirstRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(stripeStub.receivedRequests()).extracting(StripeHttpStub.StripeRequest::path)
                .containsExactlyInAnyOrder(lookupPath(firstRefund.getProviderRefundId()),
                        lookupPath(secondRefund.getProviderRefundId()));
    }

    @Test
    void shouldProcessEveryBatchWhenRefundsExceedBatchSize() {
        UUID firstRefundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var firstRefund = readRefund(firstRefundId);
        UUID secondRefundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var secondRefund = readRefund(secondRefundId);
        UUID thirdRefundId = persistRefundFlow(RefundStatus.REQUIRES_ACTION, DUE_AGE);
        var thirdRefund = readRefund(thirdRefundId);
        respondToLookup(
                firstRefund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                firstRefund.getProviderPaymentRef(),
                firstRefundId);
        respondToLookup(
                secondRefund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                secondRefund.getProviderPaymentRef(),
                secondRefundId);
        respondToLookup(
                thirdRefund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                thirdRefund.getProviderPaymentRef(),
                thirdRefundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedFirstRefund = readRefund(firstRefundId);
        var persistedSecondRefund = readRefund(secondRefundId);
        var persistedThirdRefund = readRefund(thirdRefundId);
        assertThat(persistedFirstRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedSecondRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedThirdRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(stripeStub.receivedRequests()).hasSize(3);
    }

    @Test
    void shouldNotRequestAnotherRefundWhenTheSameJobRunsAgain() {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refund = readRefund(refundId);
        respondToLookup(
                refund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                refund.getProviderPaymentRef(),
                refundId);
        paymentRefundReconciliationJob.reconcileRefunds();
        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        stripeStub.drainRequests();

        paymentRefundReconciliationJob.reconcileRefunds();

        var refundAfterRepeatedRun = readRefund(refundId);
        assertThat(refundAfterRepeatedRun.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRecoverCreatedRefundFromStripeListWhenInitialResponseWasLost() {
        UUID refundId = persistRefundFlow(RefundStatus.CREATED, DUE_AGE);
        var refund = readRefund(refundId);
        String providerRefundId = "re_" + UUID.randomUUID();
        respondWithExistingRefund(
                providerRefundId, refund.getProviderPaymentRef(), refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(providerRefundId);
        assertThat(stripeStub.receivedRequests()).isNotEmpty()
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
        assertThat(stripeStub.receivedRequests())
                .anySatisfy(stripeRequest -> assertThat(stripeRequest.queryParameters()).containsEntry("payment_intent",
                        refund.getProviderPaymentRef()));
        assertOriginalPaymentAndRefundedOrder(
                refund.getPaymentAttempt().getId(), refund.getPaymentAttempt().getOrderId());
    }

    @Test
    void shouldRetryRecentCreatedRefundWithSameLocalIdWhenStripeHasNoMatchingRefund() {
        UUID refundId = persistRefundFlow(RefundStatus.CREATED, DUE_AGE);
        var refund = readRefund(refundId);
        String providerRefundId = "re_" + UUID.randomUUID();
        stripeStub.respondTo("GET", REFUNDS_PATH, 200, emptyRefundList());
        stripeStub.respondTo("POST", REFUNDS_PATH, 200,
                refundJson(providerRefundId,
                        RefundStatus.SUCCEEDED,
                        refund.getProviderPaymentRef(),
                        refundId));

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getId()).isEqualTo(refundId);
        assertThat(stripeStub.receivedRequests()).anySatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("POST");
            assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + refundId);
            assertThat(stripeRequest.form())
                    .containsEntry("metadata[paymentRefundId]", refundId.toString())
                    .containsEntry("payment_intent", refund.getProviderPaymentRef());
        });
        assertOriginalPaymentAndRefundedOrder(
                refund.getPaymentAttempt().getId(), refund.getPaymentAttempt().getOrderId());
    }

    @Test
    void shouldNotCreateRefundWhenLookupFailedAndRemoteOutcomeIsUnknown() {
        UUID refundId = persistRefundFlow(RefundStatus.CREATED, DUE_AGE);
        var refundBeforeLookup = readRefund(refundId);
        stripeStub.respondTo("GET", REFUNDS_PATH, 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Lookup failed.\"}}");

        paymentRefundReconciliationJob.reconcileRefunds();

        assertThat(stripeStub.receivedRequests()).isNotEmpty()
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldRecoverOldCreatedRefundByMetadataWithoutCreatingAnotherRefund() {
        UUID refundId = persistRefundFlow(RefundStatus.CREATED, Duration.ofHours(25));
        var refund = readRefund(refundId);
        String providerRefundId = "re_" + UUID.randomUUID();
        respondWithExistingRefund(
                providerRefundId, refund.getProviderPaymentRef(), refundId);

        paymentRefundReconciliationJob.reconcileRefunds();

        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(stripeStub.receivedRequests()).isNotEmpty()
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
    }

    @Test
    void shouldLeaveOldCreatedRefundForManualReviewWhenStripeHasNoMatch() {
        UUID refundId = persistRefundFlow(RefundStatus.CREATED, Duration.ofHours(25));
        var refundBeforeLookup = readRefund(refundId);
        stripeStub.respondTo("GET", REFUNDS_PATH, 200, emptyRefundList());

        paymentRefundReconciliationJob.reconcileRefunds();

        assertThat(stripeStub.receivedRequests()).isNotEmpty()
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
        assertRefundUnchanged(refundId, refundBeforeLookup);
    }

    @Test
    void shouldReconcileSameRefundSafelyWhenTwoJobRunsOverlap() throws Exception {
        UUID refundId = persistRefundFlow(RefundStatus.PENDING, DUE_AGE);
        var refund = readRefund(refundId);
        respondToLookup(
                refund.getProviderRefundId(),
                RefundStatus.SUCCEEDED,
                refund.getProviderPaymentRef(),
                refundId);
        var reconciliationStart = new CountDownLatch(1);
        var reconciliationExecutor = Executors.newFixedThreadPool(2);

        try {
            var firstRun = reconciliationExecutor.submit(() -> {
                awaitReconciliationStart(reconciliationStart);
                paymentRefundReconciliationJob.reconcileRefunds();
            });
            var secondRun = reconciliationExecutor.submit(() -> {
                awaitReconciliationStart(reconciliationStart);
                paymentRefundReconciliationJob.reconcileRefunds();
            });
            reconciliationStart.countDown();
            firstRun.get(20, TimeUnit.SECONDS);
            secondRun.get(20, TimeUnit.SECONDS);

            var persistedRefund = readRefund(refundId);
            assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
            assertThat(stripeStub.receivedRequests()).isNotEmpty()
                    .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
            assertOriginalPaymentAndRefundedOrder(
                    persistedRefund.getPaymentAttempt().getId(), persistedRefund.getPaymentAttempt().getOrderId());
        } finally {
            reconciliationStart.countDown();
            reconciliationExecutor.shutdownNow();
            assertThat(reconciliationExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void awaitReconciliationStart(CountDownLatch reconciliationStart) {
        try {
            assertThat(reconciliationStart.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while starting reconciliation.", interruptedException);
        }
    }

    private UUID persistCustomer() {
        return transactionTemplate.execute(transactionStatus -> {
            UUID customerId = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Refund reconciliation customer")).getId();
            customerIds.add(customerId);
            return customerId;
        });
    }

    private UUID persistPaidOrder(UUID customerId) {
        return transactionTemplate.execute(transactionStatus -> {
            var order = OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku("REFUND-RECONCILIATION")
                            .description("Refund reconciliation item")
                            .unitPrice(new BigDecimal("123.00"))
                            .quantity(2L)
                            .build())
                    .build();
            order.paymentInProgress();
            order.markAsPaid();
            UUID orderId = orderRepository.saveAndFlush(order).getId();
            orderIds.add(orderId);
            return orderId;
        });
    }

    private UUID persistSucceededPayment(UUID orderId) {
        return transactionTemplate.execute(transactionStatus -> {
            var paymentAttempt = PaymentAttemptEntity.builder()
                    .orderId(orderId)
                    .provider(PaymentProvider.STRIPE)
                    .providerRef("pi_" + UUID.randomUUID())
                    .idempotencyKey(UUID.randomUUID().toString())
                    .amount(new BigDecimal("246.00"))
                    .currency(Currency.MXN)
                    .status(PaymentStatus.SUCCEEDED)
                    .build();
            UUID paymentId = paymentAttemptRepository.saveAndFlush(paymentAttempt).getId();
            paymentIds.add(paymentId);
            return paymentId;
        });
    }

    private UUID persistPaymentRefund(RefundStatus refundStatus, Duration timeWithoutUpdates, UUID paymentId) {
        return transactionTemplate.execute(transactionStatus -> {
            var paymentAttempt = paymentAttemptRepository.findById(paymentId).orElseThrow();
            String providerRefundId = "re_" + UUID.randomUUID();
            var paymentRefund = PaymentRefundEntity.builder()
                    .paymentAttempt(paymentAttempt)
                    .idempotencyKey(UUID.randomUUID().toString())
                    .build();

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

            UUID refundId = paymentRefundRepository.saveAndFlush(paymentRefund).getId();
            refundIds.add(refundId);
            Instant lastUpdate = EVALUATION_TIME.minus(timeWithoutUpdates);
            entityManager.createQuery("""
                    update PaymentRefundEntity refund
                    set refund.createdAt = :lastUpdate, refund.updatedAt = :lastUpdate
                    where refund.id = :refundId
                    """)
                    .setParameter("lastUpdate", lastUpdate)
                    .setParameter("refundId", refundId)
                    .executeUpdate();
            entityManager.clear();
            return refundId;
        });
    }

    private UUID persistRefundFlow(RefundStatus refundStatus, Duration timeWithoutUpdates) {
        UUID customerId = persistCustomer();
        UUID orderId = persistPaidOrder(customerId);
        UUID paymentId = persistSucceededPayment(orderId);
        return persistPaymentRefund(refundStatus, timeWithoutUpdates, paymentId);
    }

    private PaymentRefundEntity readRefund(UUID refundId) {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            var paymentRefund = paymentRefundRepository.findById(refundId).orElseThrow();
            Hibernate.initialize(paymentRefund.getPaymentAttempt());
            return paymentRefund;
        });
    }

    private void assertRefundUnchanged(UUID refundId, PaymentRefundEntity refundBeforeLookup) {
        var persistedRefund = readRefund(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(refundBeforeLookup.getStatus());
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(refundBeforeLookup.getProviderRefundId());
        assertThat(persistedRefund.getFailureReason()).isEqualTo(refundBeforeLookup.getFailureReason());
        assertThat(persistedRefund.getAmount()).isEqualTo(refundBeforeLookup.getAmount());
        assertThat(persistedRefund.getCurrency()).isEqualTo(refundBeforeLookup.getCurrency());
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeLookup.getVersion());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeLookup.getUpdatedAt());
        assertOriginalPaymentAndOrderUnchanged(
                persistedRefund.getPaymentAttempt().getId(), persistedRefund.getPaymentAttempt().getOrderId());
    }

    private void assertOriginalPaymentAndOrderUnchanged(UUID paymentId, UUID orderId) {
        assertOriginalPaymentAndOrderState(paymentId, orderId, OrderStatus.PAID);
    }

    private void assertOriginalPaymentAndRefundedOrder(UUID paymentId, UUID orderId) {
        assertOriginalPaymentAndOrderState(paymentId, orderId, OrderStatus.REFUNDED);
    }

    private void assertOriginalPaymentAndOrderState(UUID paymentId, UUID orderId, OrderStatus expectedOrderStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var paymentAttempt = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(paymentAttempt.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(paymentAttempt.getAmount()).isEqualByComparingTo("246.00");
            assertThat(order.getStatus()).isEqualTo(expectedOrderStatus);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
        });
    }

    private void assertOnlyLookupWasSent(String providerRefundId) {
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo(lookupPath(providerRefundId));
        });
    }

    private void respondToLookup(
            String providerRefundId, RefundStatus refundStatus, String paymentIntentId, UUID refundId) {
        stripeStub.respondTo(
                "GET",
                lookupPath(providerRefundId),
                200,
                refundJson(providerRefundId, refundStatus, paymentIntentId, refundId));
    }

    private String lookupPath(String providerRefundId) {
        return REFUNDS_PATH + "/" + providerRefundId;
    }

    private void respondWithExistingRefund(
            String providerRefundId,
            String paymentIntentId,
            UUID refundId) {
        stripeStub.respondTo(
                "GET",
                REFUNDS_PATH,
                200, """
                        {
                            "object":"list",
                            "data":[%s],
                            "has_more":false,
                            "url":"/v1/refunds"
                        }
                        """.formatted(
                        refundJson(providerRefundId, RefundStatus.SUCCEEDED, paymentIntentId, refundId)));

        respondToLookup(providerRefundId, RefundStatus.SUCCEEDED, paymentIntentId, refundId);
    }

    private String refundJson(String providerRefundId, RefundStatus status, String paymentIntentId, UUID refundId) {
        return """
                {
                    "id":"%s",
                    "object":"refund",
                    "status":"%s",
                    "payment_intent":"%s",
                    "amount":24600,
                    "currency":"mxn",
                    "failure_reason":"declined",
                    "metadata":{
                        "paymentRefundId":"%s"
                    }
                }
                """.formatted(providerRefundId, status, paymentIntentId, refundId);
    }

    private String emptyRefundList() {
        return "{\"object\":\"list\",\"data\":[],\"has_more\":false,\"url\":\"/v1/refunds\"}";
    }

}
