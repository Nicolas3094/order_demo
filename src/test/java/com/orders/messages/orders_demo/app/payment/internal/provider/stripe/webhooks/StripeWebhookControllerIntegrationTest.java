package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.expiredCheckoutEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.failedAsyncEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.signPayload;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.succeededPaymentEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.PostgresContainer;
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
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.EntityManager;

@TestPropertySource(properties = "payments.stripe.webhook-secret=whsec_integration_test")
@AutoConfigureMockMvc
@SpringBootTest
class StripeWebhookControllerIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String WEBHOOK_SECRET = "whsec_integration_test";
    private static final String CHECKOUT_ID = "cs_test_expired";
    private static final String PROVIDER_REF = "pi_test_success";

    private static final String WEBHOOK_PATH = "/api/v1/webhooks/stripe";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private PaymentAttemptCreationService paymentAttemptCreationService;
    @Autowired
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Autowired
    private PaymentCheckoutStateService paymentCheckoutStateService;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final List<UUID> orderIds = new ArrayList<>();
    private UUID customerId;
    private UUID productId;
    private UUID orderId;
    private UUID paymentId;
    private String productSku;

    @BeforeEach
    void setUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Webhook customer"));
            customerId = customer.getId();
            productSku = "WEBHOOK-" + UUID.randomUUID();
            var product = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku(productSku)
                    .name("Webhook product")
                    .description("Product for webhook integration")
                    .price(new BigDecimal("123.00"))
                    .currency(Currency.MXN)
                    .quantity(10L)
                    .build());
            productId = product.getId();
        });
        paymentId = createProcessingPayment();
        orderId = orderIds.getFirst();
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            orderIds.forEach(createdOrderId -> paymentAttemptRepository.deleteAll(
                    paymentAttemptRepository.findByOrderId(createdOrderId)));
            paymentAttemptRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            productRepository.deleteById(productId);
            customerRepository.deleteById(customerId);
        });
        orderIds.clear();
    }

    @Test
    void shouldAcceptSignedSuccessWithoutBearerTokenAndPersistPaidCheckout() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk())
                .andExpect(content().string(""));
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(persistedPayment.getProviderRef()).isEqualTo(PROVIDER_REF);
            assertThat(persistedPayment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(8L);
        });
    }

    @Test
    void shouldAcknowledgeRepeatedSuccessWith200WithoutRepeatingEffects() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        performWebhook(payload, signatureHeader).andExpect(status().isOk());
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk())
                .andExpect(content().string(""));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRejectInvalidSignatureWith400AndErrorJsonWithoutChangingCheckout() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, "whsec_another_secret");
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Invalid webhook signature."))
                .andExpect(jsonPath("$.path").value(WEBHOOK_PATH));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectPayloadChangedAfterSigningWith400WithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        String signatureHeader = signPayload(webhookEvent.toString(), WEBHOOK_SECRET);
        paymentIntentData(webhookEvent).put("amount_received", 1L);
        String payload = webhookEvent.toString();
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Invalid webhook signature."))
                .andExpect(jsonPath("$.path").value(WEBHOOK_PATH));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectMissingSignatureHeaderWith400WithoutChangingCheckout() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = mockMvc.perform(post(WEBHOOK_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload));

        webhookResult.andExpect(status().isBadRequest());
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectMissingBodyWith400WithoutChangingCheckout() throws Exception {
        String signatureHeader = signPayload("", WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = mockMvc.perform(post(WEBHOOK_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", signatureHeader));

        webhookResult.andExpect(status().isBadRequest());
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAcknowledgeUnhandledSignedEventWith200WithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        webhookEvent.put("type", "payment_intent.created");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk())
                .andExpect(content().string(""));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldReturn409WithErrorJsonForAmountMismatchWithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).put("amount_received", 24500L);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message")
                        .value("Payment attempt does not match with registered amount and/or currency."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldReturn404ForUnknownPaymentWithoutChangingExistingCheckout() throws Exception {
        String payload = succeededPaymentEvent(UUID.randomUUID()).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.message").value("Payment attempt not found."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldReturn500ForIncompatibleEventVersionWithoutAcknowledgingOrChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        webhookEvent.put("api_version", "2017-01-27");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.message").value("Unexpected server error."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    private ResultActions performWebhook(String payload, String signatureHeader) throws Exception {
        return mockMvc.perform(post(WEBHOOK_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", signatureHeader)
                .content(payload));
    }

    @Test
    void shouldAcceptSignedExpirationWithoutBearerTokenAndPersistCancellation() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk()).andExpect(content().string(""));
        assertExpiredCheckoutCancelled();
    }

    @Test
    void shouldAcknowledgeRepeatedExpirationWith200WithoutRepeatingEffects() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        performWebhook(payload, signatureHeader).andExpect(status().isOk());
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk()).andExpect(content().string(""));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertExpiredCheckoutCancelled();
    }

    @Test
    void shouldRejectAnotherCheckoutExpirationWith409WithoutChangingCheckout() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, "cs_another_checkout").toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Checkout session does not match the payment attempt."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectExpirationOfPaidAttemptWith409WithoutChangingCheckout() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, PROVIDER_REF);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void shouldRejectExpiredSessionWithIncompleteMetadataWith400WithoutChangingCheckout(String metadataValue)
            throws Exception {
        associateCheckout();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", metadataValue);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Webhook metadata must contain a paymentAttemptId."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectExpiredSessionWithInvalidUuidWith400WithoutChangingCheckout() throws Exception {
        associateCheckout();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", "invalid-uuid");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Webhook paymentAttemptId must be a valid UUID."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectSuccessWithoutMetadataWith400WithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).remove("metadata");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Webhook metadata must contain a paymentAttemptId."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAcceptSignedAsyncFailureWithoutBearerTokenAndPersistFailure() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk()).andExpect(content().string(""));
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(402);
            assertThat(payment.getFailureMessage()).isEqualTo("Stripe asynchronous payment failed.");
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
        });
    }

    @Test
    void shouldAcknowledgeRepeatedAsyncFailureWith200WithoutRepeatingEffects() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        performWebhook(payload, signatureHeader).andExpect(status().isOk());
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isOk()).andExpect(content().string(""));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getFailureMessage())
                .isEqualTo("Stripe asynchronous payment failed.");
    }

    @Test
    void shouldRejectAsyncFailureForAnotherSessionWith409WithoutChangingCheckout() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, "cs_another_checkout").toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        var webhookResult = performWebhook(payload, signatureHeader);

        webhookResult.andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Checkout session does not match the payment attempt."));
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    private void associateCheckout() {
        paymentCheckoutStateService.associateCheckout(orderId, paymentId, PaymentProvider.STRIPE,
                CHECKOUT_ID, "https://checkout.stripe.test/local");
    }

    private void assertExpiredCheckoutCancelled() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(payment.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
            assertThat(payment.getProviderRef()).isNull();
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(order.getItems()).hasSize(1);
            assertThat(order.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        });
    }

    private UUID createProcessingPayment() {
        UUID createdOrderId = transactionTemplate.execute(transactionStatus -> {
            var order = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku(productSku)
                            .description("Webhook item")
                            .unitPrice(new BigDecimal("123.00"))
                            .quantity(2L)
                            .build())
                    .build());
            return order.getId();
        });
        orderIds.add(createdOrderId);
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                UUID.randomUUID().toString());
        var paymentAttemptResponse = paymentAttemptCreationService.createPaymentAttempt(
                createdOrderId, createPaymentRequest);
        paymentAttemptTransitionService.startProcessing(createdOrderId, paymentAttemptResponse.id());
        return paymentAttemptResponse.id();
    }

    private ObjectNode paymentIntentData(ObjectNode webhookEvent) {
        return (ObjectNode) webhookEvent.at("/data/object");
    }

    private CheckoutState readCheckoutState(UUID currentPaymentId) {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            var payment = paymentAttemptRepository.findById(currentPaymentId).orElseThrow();
            var order = orderRepository.findById(payment.getOrderId()).orElseThrow();
            var product = productRepository.findById(productId).orElseThrow();
            return new CheckoutState(payment.getStatus(), payment.getProviderRef(), payment.getVersion(),
                    payment.getAmount(), order.getStatus(), order.getVersion(), order.getAmountTotal(),
                    product.getQuantity());
        });
    }

    private record CheckoutState(PaymentStatus paymentStatus, String providerRef, Long paymentVersion,
            BigDecimal paymentAmount, OrderStatus orderStatus, Long orderVersion, BigDecimal orderTotal,
            Long stock) {
    }
}
