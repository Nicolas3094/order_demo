package com.orders.messages.orders_demo.app.payment.internal.reconciliation;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.failedAsyncEvent;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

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
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutStateService;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.EntityManager;

/** Connects the real scheduled-job entry point, Stripe gateway, HTTP SDK and PostgreSQL transactions. */
@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000"
})
@SpringBootTest(properties = {
        "payments.stripe.success-url=http://localhost:3000/checkout/success",
        "payments.stripe.cancel-url=http://localhost:3000/checkout/cancel"
})
class StripePaymentReconciliationIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String CHECKOUT_ID = "cs_test_reconciliation";
    private static final String INTENT_ID = "pi_test_reconciliation";
    private static final String SESSION_PATH = "/v1/checkout/sessions/" + CHECKOUT_ID;
    private static final String INTENT_PATH = "/v1/payment_intents/" + INTENT_ID;

    @Autowired
    private PaymentReconciliationJob paymentReconciliationJob;
    @Autowired
    private PaymentAttemptCreationService paymentAttemptCreationService;
    @Autowired
    private PaymentCheckoutStateService paymentCheckoutStateService;
    @Autowired
    private PaymentAttemptRepository paymentRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private StripeHttpStub stripeStub;

    private UUID customerId;
    private UUID productId;
    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        stripeStub.respondTo("GET", "/v1/events", 200,
                "{\"object\":\"list\",\"data\":[],\"has_more\":false,\"url\":\"/v1/events\"}");
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("open", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, intentResponse(24600L, "mxn"));
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Reconciliation customer"));
            customerId = customer.getId();
            var product = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku("RECONCILE-" + UUID.randomUUID())
                    .name("Reconciliation product")
                    .description("Product")
                    .price(new BigDecimal("123.00"))
                    .currency(Currency.MXN)
                    .quantity(10L)
                    .build());
            productId = product.getId();
            var order = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku(product.getSku())
                            .description("Item")
                            .unitPrice(new BigDecimal("123.00"))
                            .quantity(2L)
                            .build())
                    .build());
            orderId = order.getId();
        });
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                UUID.randomUUID().toString());
        paymentId = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest).id();
        paymentCheckoutStateService.prepareCheckout(orderId, paymentId, PaymentProvider.STRIPE);
        paymentCheckoutStateService.associateCheckout(orderId, paymentId, PaymentProvider.STRIPE,
                CHECKOUT_ID, "https://checkout.stripe.test/reconciliation");
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_attempt SET updated_at = :updatedAt WHERE id = :paymentId")
                .setParameter("updatedAt", Instant.now().minusSeconds(1200))
                .setParameter("paymentId", paymentId)
                .executeUpdate());
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRepository.deleteAll(paymentRepository.findByOrderId(orderId));
            paymentRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            productRepository.deleteById(productId);
            customerRepository.deleteById(customerId);
        });
    }

    @Test
    void shouldRecoverStripeSuccessWithoutWebhookAndPersistPaidOrderWithoutChangingReservedStock() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));

        paymentReconciliationJob.reconcileProcessingPayments();

        var checkoutState = readCheckoutState();
        assertThat(checkoutState.paymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(checkoutState.providerRef()).isEqualTo(INTENT_ID);
        assertThat(checkoutState.orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(checkoutState.orderTotal()).isEqualByComparingTo("246.00");
        assertThat(checkoutState.stock()).isEqualTo(8L);
        assertStripeGetRequest(SESSION_PATH);
        assertStripeGetRequest(INTENT_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRecoverRemoteExpirationAndRestoreStockOnlyOnceAcrossJobExecutions() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("expired", "unpaid"));
        paymentReconciliationJob.reconcileProcessingPayments();
        var stateAfterCancellation = readCheckoutState();
        var firstLookup = stripeStub.awaitRequest();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(firstLookup.method()).isEqualTo("GET");
        assertThat(firstLookup.path()).isEqualTo(SESSION_PATH);
        assertThat(stateAfterCancellation.paymentStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(stateAfterCancellation.orderStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(stateAfterCancellation.stock()).isEqualTo(10L);
        assertThat(readCheckoutState()).isEqualTo(stateAfterCancellation);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepOpenCheckoutProcessingWithUnchangedVersionsAndStock() throws Exception {
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeGetRequest(SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenStripeReportsSuccessWithDifferentReceivedAmount() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, intentResponse(24500L, "mxn"));
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeGetRequest(SESSION_PATH);
        assertStripeGetRequest(INTENT_PATH);
    }

    @Test
    void shouldKeepReservationWhenStripeReportsSuccessInDifferentCurrency() {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, intentResponse(24600L, "usd"));
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldKeepReservationOnProviderErrorAndRecoverOnNextJobExecution() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 500, """
                {"error":{"type":"api_error","message":"Stripe temporarily unavailable."}}
                """);
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeGetRequest(SESSION_PATH);

        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState().paymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(readCheckoutState().orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(readCheckoutState().stock()).isEqualTo(8L);
        assertStripeGetRequest(SESSION_PATH);
        assertStripeGetRequest(INTENT_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRecoverConfirmedAsyncFailureWithoutWebhookAndRestoreStockOnlyOnce() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        stripeStub.respondTo("GET", "/v1/events", 200, failedEventList(CHECKOUT_ID, INTENT_ID));

        paymentReconciliationJob.reconcileProcessingPayments();

        assertStripeGetRequest(SESSION_PATH);
        assertStripeGetRequest(INTENT_PATH);
        assertStripeGetRequest("/v1/events");
        var failedCheckoutState = readCheckoutState();
        assertThat(failedCheckoutState.paymentStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(failedCheckoutState.orderStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(failedCheckoutState.stock()).isEqualTo(10L);
        var failedPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(failedPayment.getFailureCode()).isEqualTo(402);
        assertThat(failedPayment.getFailureMessage()).isEqualTo("Stripe asynchronous payment failed.");

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(failedCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenFailedIntentHasNoConfirmedAsyncFailureEvent() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeGetRequest(SESSION_PATH);
        assertStripeGetRequest(INTENT_PATH);
        assertStripeGetRequest("/v1/events");
    }

    @Test
    void shouldKeepReservationWhenAsyncFailureEventBelongsToAnotherCheckout() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        stripeStub.respondTo("GET", "/v1/events", 200, failedEventList("cs_another_checkout", INTENT_ID));
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldKeepReservationOnEventApiErrorAndRecoverConfirmedFailureOnRetry() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        stripeStub.respondTo("GET", "/v1/events", 500, """
                {"error":{"type":"api_error","message":"Event API unavailable."}}
                """);
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeGetRequest(SESSION_PATH);
        assertStripeGetRequest(INTENT_PATH);
        assertStripeGetRequest("/v1/events");

        stripeStub.respondTo("GET", "/v1/events", 200, failedEventList(CHECKOUT_ID, INTENT_ID));

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState().paymentStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(readCheckoutState().orderStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(readCheckoutState().stock()).isEqualTo(10L);
    }

    private void assertStripeGetRequest(String expectedPath) throws InterruptedException {
        var stripeRequest = stripeStub.awaitRequest();

        assertThat(stripeRequest.method()).isEqualTo("GET");
        assertThat(stripeRequest.path()).isEqualTo(expectedPath);
    }

    private String failedIntentResponse() {
        return """
                {"id":"pi_test_reconciliation","object":"payment_intent","status":"requires_payment_method",
                 "amount":24600,"amount_received":0,"currency":"mxn"}
                """;
    }

    private String failedEventList(String checkoutId, String intentId) throws Exception {
        var failureEvent = failedAsyncEvent(paymentId, checkoutId);
        ObjectNode checkoutData = (ObjectNode) failureEvent.at("/data/object");
        checkoutData.put("payment_intent", intentId);
        return "{\"object\":\"list\",\"data\":[%s],\"has_more\":false,\"url\":\"/v1/events\"}"
                .formatted(failureEvent.toString());
    }

    private CheckoutState readCheckoutState() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            var payment = paymentRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            return new CheckoutState(payment.getStatus(), payment.getProviderRef(), payment.getVersion(),
                    order.getStatus(), order.getVersion(), order.getAmountTotal(),
                    productRepository.findById(productId).orElseThrow().getQuantity());
        });
    }

    private static String checkoutResponse(String checkoutStatus, String paymentStatus) {
        return """
                {"id":"cs_test_reconciliation","object":"checkout.session","status":"%s",
                 "payment_status":"%s","payment_intent":"pi_test_reconciliation"}
                """.formatted(checkoutStatus, paymentStatus);
    }

    private static String intentResponse(long receivedAmount, String currency) {
        return """
                {"id":"pi_test_reconciliation","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":%d,"currency":"%s"}
                """.formatted(receivedAmount, currency);
    }

    private record CheckoutState(PaymentStatus paymentStatus, String providerRef, Long paymentVersion,
            OrderStatus orderStatus, Long orderVersion, BigDecimal orderTotal, Long stock) {
    }

}
