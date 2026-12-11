package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundEntity;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRecoveryService;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRepository;
import com.stripe.exception.ApiException;

import jakarta.persistence.EntityManager;

@SpringBootTest
@Import({ StripeHttpTestConfiguration.class, StripeRefundRecoveryIntegrationTest.FixedClockConfiguration.class })
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000",
        "payments.refund-reconciliation.initial-delay=3600000"
})
class StripeRefundRecoveryIntegrationTest extends PostgresContainer {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    private static final String PROVIDER_PAYMENT_REF = "pi_recovery_original";
    private static final String PROVIDER_REFUND_ID = "re_recovered";

    @Autowired
    private PaymentRefundRecoveryService paymentRefundRecoveryService;
    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private StripeHttpStub stripeStub;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private UUID customerId;
    private UUID orderId;
    private UUID paymentId;
    private String paymentIdempotencyKey;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        paymentIdempotencyKey = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(transactionStatus -> {

            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Refund customer"));

            customerId = customer.getId();

            var order = OrderEntity.builder().customerId(customerId).currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku("REFUND-SKU")
                            .description("Refund item")
                            .quantity(2L)
                            .unitPrice(new BigDecimal("123.00"))
                            .build())
                    .build();

            order.paymentInProgress();
            order.markAsPaid();
            orderId = orderRepository.saveAndFlush(order).getId();

            paymentId = paymentAttemptRepository.saveAndFlush(
                    PaymentAttemptEntity.builder()
                            .orderId(orderId)
                            .provider(PaymentProvider.STRIPE)
                            .providerRef(PROVIDER_PAYMENT_REF)
                            .idempotencyKey(paymentIdempotencyKey)
                            .amount(new BigDecimal("246.00"))
                            .currency(Currency.MXN)
                            .status(PaymentStatus.SUCCEEDED)
                            .build())
                    .getId();
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey)
                    .ifPresent(paymentRefundRepository::delete);
            paymentRefundRepository.flush();
            paymentAttemptRepository.flush();
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            customerRepository.deleteById(customerId);
        });
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void shouldRecoverOldRefundByMetadataWithoutCreatingAnotherOrChangingLocalState(RefundStatus providerStatus) {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(90000));
        var refundBeforeRecovery = readRefund(refundId);
        var existingRefundPayload = refundPayload(providerStatus, refundId);
        stripeStub.respondTo("GET", "/v1/refunds", 200, refundList(existingRefundPayload));

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        var providerResult = recoveredRefund.orElseThrow();
        assertThat(providerResult.status()).isEqualTo(providerStatus);
        assertThat(providerResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(providerResult.providerPaymentRef()).isEqualTo(PROVIDER_PAYMENT_REF);
        assertThat(providerResult.amount()).isEqualByComparingTo("246.00");
        assertThat(providerResult.currency()).isEqualTo(Currency.MXN);
        assertOnlyMetadataLookup();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @CsvSource({ "0", "3600", "82799" })
    void shouldRetryCreationWithSameRefundIdInsideRecoveryWindow(long ageInSeconds) throws Exception {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(ageInSeconds));
        var refundBeforeRecovery = readRefund(refundId);
        stripeStub.respondTo("GET", "/v1/refunds", 200, emptyRefundList());
        stripeStub.respondTo("POST", "/v1/refunds", 200, refundPayload(RefundStatus.PENDING, refundId).toString());

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund.orElseThrow().status()).isEqualTo(RefundStatus.PENDING);
        assertThat(recoveredRefund.orElseThrow().providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        var creationRequest = stripeStub.awaitRequest();
        assertThat(creationRequest.method()).isEqualTo("POST");
        assertThat(creationRequest.idempotencyKey()).isEqualTo("refund:" + refundId);
        assertThat(creationRequest.form()).containsEntry("payment_intent", PROVIDER_PAYMENT_REF)
                .containsEntry("metadata[paymentRefundId]", refundId.toString());
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @CsvSource({ "82800", "90000", "-1" })
    void shouldSearchWithoutCreatingWhenOutsideRecoveryWindow(long ageInSeconds) {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(ageInSeconds));
        var refundBeforeRecovery = readRefund(refundId);
        stripeStub.respondTo("GET", "/v1/refunds", 200, emptyRefundList());

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        assertOnlyMetadataLookup();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "PENDING", "REQUIRES_ACTION" })
    void shouldRecoverAnyOpenRefundWithoutProviderReference(RefundStatus localStatus) {
        UUID refundId = persistRefund(localStatus, NOW.minusSeconds(3600));
        var refundBeforeRecovery = readRefund(refundId);
        stripeStub.respondTo("GET", "/v1/refunds", 200, refundList(refundPayload(RefundStatus.SUCCEEDED, refundId)));

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund.orElseThrow().status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertOnlyMetadataLookup();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void shouldSkipTerminalRefundWithoutCallingProvider(RefundStatus localStatus) {
        UUID refundId = persistRefund(localStatus, NOW.minusSeconds(3600));
        var refundBeforeRecovery = readRefund(refundId);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldSkipRefundWithKnownProviderReferenceWithoutCallingProvider() {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(3600));
        transactionTemplate.executeWithoutResult(status -> {
            var paymentRefund = paymentRefundRepository.findById(refundId).orElseThrow();
            paymentRefund.markAsPending(PROVIDER_REFUND_ID);
            paymentRefundRepository.saveAndFlush(paymentRefund);
        });
        var refundBeforeRecovery = readRefund(refundId);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldSkipMissingRefundWithoutCallingProviderOrCreatingLocalRefund() {
        UUID missingRefundId = UUID.randomUUID();

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, missingRefundId);

        assertThat(recoveredRefund).isEmpty();
        assertThat(paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey)).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldSkipRefundFromAnotherPaymentWithoutCallingProvider() {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(3600));
        UUID anotherPaymentId = UUID.randomUUID();
        var refundBeforeRecovery = readRefund(refundId);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, anotherPaymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldSkipRefundFromAnotherOrderWithoutCallingProvider() {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(3600));
        UUID anotherOrderId = UUID.randomUUID();
        var refundBeforeRecovery = readRefund(refundId);

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(anotherOrderId, paymentId, refundId);

        assertThat(recoveredRefund).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldPreserveLocalRefundWhenProviderLookupFailsWithoutRetryingCreation() {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(3600));
        var refundBeforeRecovery = readRefund(refundId);
        stripeStub.respondTo("GET", "/v1/refunds", 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Unavailable\"}}");

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class).hasCauseInstanceOf(ApiException.class);
        assertOnlyMetadataLookup();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldRejectCallerTransactionBeforeContactingProvider() {
        UUID refundId = persistRefund(RefundStatus.CREATED, NOW.minusSeconds(3600));
        var refundBeforeRecovery = readRefund(refundId);

        Throwable recoveryFailure = catchThrowable(() -> transactionTemplate.executeWithoutResult(status ->
                paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId)));

        assertThat(recoveryFailure).isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("Refund recovery must run outside a database transaction.");
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertLocalStateUnchanged(refundBeforeRecovery);
    }

    private UUID persistRefund(RefundStatus refundStatus, Instant createdAt) {
        return transactionTemplate.execute(status -> {
            var originalPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var paymentRefund = PaymentRefundEntity.builder()
                    .paymentAttempt(originalPayment)
                    .idempotencyKey(paymentIdempotencyKey)
                    .build();
            UUID refundId = paymentRefundRepository.saveAndFlush(paymentRefund).getId();
            entityManager.createQuery("update PaymentRefundEntity refund set refund.status = :status, refund.createdAt = :createdAt where refund.id = :refundId")
                    .setParameter("status", refundStatus)
                    .setParameter("createdAt", createdAt)
                    .setParameter("refundId", refundId)
                    .executeUpdate();
            entityManager.clear();
            return refundId;
        });
    }

    private PaymentRefundEntity readRefund(UUID refundId) {
        return transactionTemplate.execute(status -> {
            entityManager.clear();
            return paymentRefundRepository.findById(refundId).orElseThrow();
        });
    }

    private void assertLocalStateUnchanged(PaymentRefundEntity refundBeforeRecovery) {
        var persistedRefund = readRefund(refundBeforeRecovery.getId());
        assertThat(persistedRefund.getStatus()).isEqualTo(refundBeforeRecovery.getStatus());
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(refundBeforeRecovery.getProviderRefundId());
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeRecovery.getVersion());
        assertThat(persistedRefund.getCreatedAt()).isEqualTo(refundBeforeRecovery.getCreatedAt());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeRecovery.getUpdatedAt());
        assertThat(persistedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(persistedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey))
                .hasValueSatisfying(paymentRefund -> assertThat(paymentRefund.getId()).isEqualTo(persistedRefund.getId()));
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    private void assertOnlyMetadataLookup() {
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo("/v1/refunds");
            assertThat(stripeRequest.queryParameters()).containsEntry("payment_intent", PROVIDER_PAYMENT_REF);
        });
    }

    private ObjectNode refundPayload(RefundStatus refundStatus, UUID refundId) {
        var refundPayload = objectMapper.createObjectNode();
        refundPayload.put("id", PROVIDER_REFUND_ID);
        refundPayload.put("object", "refund");
        refundPayload.put("payment_intent", PROVIDER_PAYMENT_REF);
        refundPayload.put("amount", 24600);
        refundPayload.put("currency", "mxn");
        refundPayload.put("status", refundStatus.getName());
        refundPayload.put("failure_reason", "declined");
        refundPayload.putObject("metadata").put("paymentRefundId", refundId.toString());
        return refundPayload;
    }

    private String refundList(ObjectNode refundPayload) {
        var refundList = objectMapper.createObjectNode();
        refundList.put("object", "list");
        refundList.put("has_more", false);
        refundList.put("url", "/v1/refunds");
        refundList.putArray("data").add(refundPayload);
        return refundList.toString();
    }

    private String emptyRefundList() {
        return "{\"object\":\"list\",\"has_more\":false,\"url\":\"/v1/refunds\",\"data\":[]}";
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfiguration {
        @Bean
        @Primary
        Clock refundRecoveryClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}
