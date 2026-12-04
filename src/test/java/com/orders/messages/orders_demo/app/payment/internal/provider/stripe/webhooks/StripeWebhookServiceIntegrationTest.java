package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.expiredCheckoutEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.failedAsyncEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.signPayload;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.succeededPaymentEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.time.Instant;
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
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutStateService;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.EntityManager;

@TestPropertySource(properties = "payments.stripe.webhook-secret=whsec_integration_test")
@SpringBootTest
class StripeWebhookServiceIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String WEBHOOK_SECRET = "whsec_integration_test";
    private static final String CHECKOUT_ID = "cs_test_expired";
    private static final String PROVIDER_REF = "pi_test_success";

    @Autowired
    private StripeWebhookService stripeWebhookService;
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
    void shouldPersistSucceededPaymentAndPaidOrderWithoutReservingStockAgain() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            var persistedProduct = productRepository.findById(productId).orElseThrow();
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(persistedPayment.getProviderRef()).isEqualTo(PROVIDER_REF);
            assertThat(persistedPayment.getProvider()).isEqualTo(PaymentProvider.STRIPE);
            assertThat(persistedPayment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(persistedPayment.getCurrency()).isEqualTo(Currency.MXN);
            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            assertThat(persistedOrder.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(persistedProduct.getQuantity()).isEqualTo(8L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        });
    }

    @Test
    void shouldAcceptRepeatedSuccessWithoutChangingVersionsOrStock() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);
        var stateAfterFirstSuccess = readCheckoutState(paymentId);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertThat(readCheckoutState(paymentId)).isEqualTo(stateAfterFirstSuccess);
        assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRejectInvalidSignatureWithoutChangingCheckout() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, "whsec_another_secret");
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookSignatureException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectPayloadChangedAfterSigningWithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        String originalPayload = webhookEvent.toString();
        String signatureHeader = signPayload(originalPayload, WEBHOOK_SECRET);
        paymentIntentData(webhookEvent).put("amount_received", 1L);
        String changedPayload = webhookEvent.toString();
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(changedPayload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookSignatureException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectExpiredSignatureWithoutChangingCheckout() throws Exception {
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET,
                Instant.now().minusSeconds(3600).getEpochSecond());
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookSignatureException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldIgnoreUnhandledSignedEventWithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        webhookEvent.put("type", "payment_intent.created");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @ParameterizedTest
    @ValueSource(longs = { 24599L, 24601L })
    void shouldRejectDifferentReceivedAmountWithoutChangingCheckout(long receivedAmount) throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).put("amount_received", receivedAmount);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment attempt does not match with registered amount and/or currency.");
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectDifferentCurrencyWithoutChangingCheckout() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).put("currency", "usd");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectMissingPaymentWithoutChangingExistingCheckout() throws Exception {
        String payload = succeededPaymentEvent(UUID.randomUUID()).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(PaymentNotFoundException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRejectSuccessForCancelledPaymentWithoutReservingRestoredStock() throws Exception {
        paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var cancelledCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(cancelledCheckoutState);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
    }

    @Test
    void shouldRollBackPaymentSuccessWhenOrderCannotBeMarkedPaid() throws Exception {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            persistedOrder.markAsPending();
        });
        String payload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidOrderStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectProviderReferenceUsedByAnotherPaymentWithoutChangingEitherCheckout() throws Exception {
        UUID secondPaymentId = createProcessingPayment();
        String firstPayload = succeededPaymentEvent(paymentId).toString();
        stripeWebhookService.handleWebhookEvent(firstPayload, signPayload(firstPayload, WEBHOOK_SECRET));
        String secondPayload = succeededPaymentEvent(secondPaymentId).toString();
        String signatureHeader = signPayload(secondPayload, WEBHOOK_SECRET);
        var firstCheckoutState = readCheckoutState(paymentId);
        var secondCheckoutState = readCheckoutState(secondPaymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(secondPayload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("A successful payment has the same provider reference.");
        assertThat(readCheckoutState(paymentId)).isEqualTo(firstCheckoutState);
        assertThat(readCheckoutState(secondPaymentId)).isEqualTo(secondCheckoutState);
    }

    /*
     * EXPIRED
     */

    @Test
    void shouldCancelExpiredCheckoutRestoreStockAndKeepOrderItems() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertExpiredCheckoutCancelled();
    }

    @Test
    void shouldIgnoreRepeatedExpirationWithoutRestoringStockOrChangingVersionsAgain() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);
        var initialCheckoutState = readCheckoutState(paymentId);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertExpiredCheckoutCancelled();
    }

    @Test
    void shouldRejectExpirationForAnotherCheckoutWithoutChangingPersistedState() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, "cs_another_checkout").toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Checkout session does not match the payment attempt.");
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectExpirationAfterSuccessfulPaymentWithoutRestoringStock() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, PROVIDER_REF);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(8L);
    }

    @Test
    void shouldRollBackExpiredPaymentCancellationAndStockWhenOrderCannotReturnToPending() throws Exception {
        associateCheckout();
        String payload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        transactionTemplate.executeWithoutResult(
                transactionStatus -> orderRepository.findById(orderId).orElseThrow().markAsPending());
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidOrderStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void shouldRejectExpiredSessionWithIncompleteMetadataWithoutChangingCheckout(String metadataValue)
            throws Exception {
        associateCheckout();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", metadataValue);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a paymentAttemptId.");
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectExpiredSessionWithInvalidUuidWithoutChangingCheckout() throws Exception {
        associateCheckout();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", "invalid-uuid");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook paymentAttemptId must be a valid UUID.");
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRecordAsyncFailureRestoreReservedStockAndKeepOrderItems() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertAsyncFailurePersisted();
    }

    @Test
    void shouldAcceptRepeatedAsyncFailureWithoutChangingVersionsOrRestoringStockTwice() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);
        var initialCheckoutState = readCheckoutState(paymentId);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertAsyncFailurePersisted();
    }

    @Test
    void shouldRejectAsyncFailureForAnotherSessionWithoutChangingCheckout() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, "cs_another_checkout").toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Checkout session does not match the payment attempt.");
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectAsyncFailureAfterSuccessWithoutRestoringStock() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, PROVIDER_REF);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(8L);
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getFailureCode()).isNull();
    }

    @Test
    void shouldRejectAsyncFailureAfterCancellationWithoutRestoringStockAgain() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
    }

    @Test
    void shouldRejectAsyncFailureWhenPreviousFailureDetailsDifferWithoutChangingCheckout() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Another recorded failure.");
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getFailureMessage())
                .isEqualTo("Another recorded failure.");
    }

    @Test
    void shouldRollBackAsyncFailureAndStockRestorationWhenOrderCannotReturnToPending() throws Exception {
        associateCheckout();
        String payload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        transactionTemplate.executeWithoutResult(
                transactionStatus -> orderRepository.findById(orderId).orElseThrow().markAsPending());
        var initialCheckoutState = readCheckoutState(paymentId);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidOrderStateException.class);
        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
        var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
        assertThat(persistedPayment.getFailureCode()).isNull();
        assertThat(persistedPayment.getFailureMessage()).isNull();
    }

    @Test
    void shouldIgnoreRetryablePaymentIntentFailureWithoutReleasingReservation() throws Exception {
        var webhookEvent = succeededPaymentEvent(paymentId);
        webhookEvent.put("type", "payment_intent.payment_failed");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        var initialCheckoutState = readCheckoutState(paymentId);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        assertThat(readCheckoutState(paymentId)).isEqualTo(initialCheckoutState);
    }

    private void assertAsyncFailurePersisted() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(402);
            assertThat(payment.getFailureMessage()).isEqualTo("Stripe asynchronous payment failed.");
            assertThat(payment.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
            assertThat(payment.getProviderRef()).isNull();
            assertThat(payment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(order.getItems()).hasSize(1);
            assertThat(order.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        });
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
