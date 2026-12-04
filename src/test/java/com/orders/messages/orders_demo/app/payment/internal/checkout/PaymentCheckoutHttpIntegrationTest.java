package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.expiredCheckoutEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.failedAsyncEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.signPayload;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.succeededPaymentEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.api.CreateOrderItemRequest;
import com.orders.messages.orders_demo.app.order.api.CreateOrderRequest;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAsyncPaymentFailure;
import com.orders.messages.orders_demo.app.payment.internal.reconciliation.PaymentReconciliationJob;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.EntityManager;

@AutoConfigureMockMvc
@Import({ StripeHttpTestConfiguration.class, PaymentCheckoutHttpIntegrationTest.CheckoutClockConfiguration.class })
@TestPropertySource(properties = {
        "payments.stripe.webhook-secret=whsec_checkout_http",
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000"
})
@SpringBootTest(properties = {
        "payments.stripe.success-url=http://localhost:3000/checkout/success",
        "payments.stripe.cancel-url=http://localhost:3000/checkout/cancel"
})
class PaymentCheckoutHttpIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;
    private static final AtomicInteger NEXT_CLIENT_ADDRESS = new AtomicInteger();
    private final String testClientAddress = "2001:db8::"
            + Integer.toHexString(NEXT_CLIENT_ADDRESS.incrementAndGet());


    private static final String PASSWORD = "strong_password";
    private static final String CHECKOUT_ID = "cs_test_http_checkout";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/http-checkout";
    private static final String WEBHOOK_SECRET = "whsec_checkout_http";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private StripeHttpStub stripeHttpStub;
    @Autowired
    private PaymentReconciliationJob paymentReconciliationJob;
    @Autowired
    private CheckoutTestClock checkoutTestClock;

    private final List<UUID> additionalCustomerIds = new ArrayList<>();
    private final List<UUID> additionalAccountIds = new ArrayList<>();

    private UUID accountId;
    private UUID customerId;
    private UUID productId;
    private UUID orderId;
    private String email;
    private String productSku;

    @BeforeEach
    void setUp() {
        stripeHttpStub.reset();
        configureCheckoutCreationResponse();
        configureCheckoutLookupResponse("open", "unpaid");
        stripeHttpStub.respondTo(
                "POST",
                "/v1/checkout/sessions/" + CHECKOUT_ID + "/expire",
                200,
                checkoutSessionJson("expired", "unpaid"));
        checkoutTestClock.reset();
        email = UUID.randomUUID() + "@example.com";
        productSku = "HTTP-CHECKOUT-" + UUID.randomUUID();
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var customer = customerRepository.saveAndFlush(new CustomerEntity(email, "Checkout customer"));
            customerId = customer.getId();
            var userAccount = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customerId)
                    .email(email)
                    .passwordHash(passwordEncoder.encode(PASSWORD))
                    .emailVerified(true)
                    .build());
            accountId = userAccount.getId();
            var product = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku(productSku)
                    .name("Checkout product")
                    .description("Product for HTTP checkout")
                    .price(new BigDecimal("123.00"))
                    .currency(Currency.MXN)
                    .quantity(5L)
                    .build());
            productId = product.getId();
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            if (orderId != null) {
                paymentAttemptRepository.deleteAll(paymentAttemptRepository.findByOrderId(orderId));
                paymentAttemptRepository.flush();
                orderRepository.deleteById(orderId);
                orderRepository.flush();
            }
            additionalAccountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.deleteById(accountId);
            userAccountRepository.flush();
            additionalCustomerIds.forEach(customerRepository::deleteById);
            customerRepository.deleteById(customerId);
            productRepository.deleteById(productId);
        });
    }

    @Test
    void shouldCompleteCheckoutThroughHttpWithSignedSuccessPaidOrderAndStockReservedOnce() throws Exception {

        String ownerAuthorization = loginThroughHttp();
        orderId = createOrderThroughHttp(ownerAuthorization);
        addItemsThroughHttp(ownerAuthorization);
        String idempotencyKey = UUID.randomUUID().toString();
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, idempotencyKey);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(5L);
        var checkoutResult = mockMvc.perform(
                post("/api/v1/orders/{orderId}/payments", orderId)
                        .with(fromTestClient())
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createPaymentRequest)))
                .andExpect(status().isCreated());

        var checkoutResponse = objectMapper.readValue(
                checkoutResult.andReturn().getResponse().getContentAsString(), PaymentCheckoutResponse.class);
        UUID paymentId = checkoutResponse.paymentAttemptId();
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getIdempotencyKey())
                .isEqualTo(idempotencyKey);
        assertThat(checkoutResponse.provider()).isEqualTo(PaymentProvider.STRIPE);
        assertThat(checkoutResponse.providerCheckoutId()).isEqualTo(CHECKOUT_ID);
        assertThat(checkoutResponse.checkoutUrl()).isEqualTo(CHECKOUT_URL);
        var stripeRequest = stripeHttpStub.awaitRequest();
        assertThat(stripeRequest).isNotNull();
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.path()).isEqualTo("/v1/checkout/sessions");
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("checkout-session:" + paymentId);
        assertThat(stripeRequest.form()).containsEntry("metadata[paymentAttemptId]", paymentId.toString())
                .containsEntry("payment_intent_data[metadata][paymentAttemptId]", paymentId.toString())
                .containsEntry("line_items[0][price_data][unit_amount]", "24600")
                .containsEntry("line_items[0][price_data][currency]", "mxn");
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);

        String webhookPayload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(webhookPayload, WEBHOOK_SECRET);

        var webhookResult = mockMvc.perform(post("/api/v1/webhooks/stripe")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", signatureHeader)
                .content(webhookPayload));

        webhookResult.andExpect(status().isOk());
        assertCheckoutState(paymentId, PaymentStatus.SUCCEEDED, OrderStatus.PAID);
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getProviderRef())
                .isEqualTo("pi_test_success");
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReuseCheckoutForRepeatedIdempotencyKeyWithoutAnotherStripeRequestOrStockReservation() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        String idempotencyKey = UUID.randomUUID().toString();
        var firstCheckout = createCheckoutThroughHttp(ownerAuthorization, idempotencyKey);
        var originalCheckoutState = readCheckoutSnapshot(firstCheckout.paymentAttemptId());
        var firstStripeRequest = stripeHttpStub.awaitRequest();

        var repeatedCheckout = createCheckoutThroughHttp(ownerAuthorization, idempotencyKey);

        assertThat(repeatedCheckout).isEqualTo(firstCheckout);
        assertThat(firstStripeRequest.idempotencyKey())
                .isEqualTo("checkout-session:" + firstCheckout.paymentAttemptId());
        assertThat(readCheckoutSnapshot(firstCheckout.paymentAttemptId())).isEqualTo(originalCheckoutState);
        assertCheckoutState(firstCheckout.paymentAttemptId(), PaymentStatus.PROCESSING,
                OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectCheckoutWithInsufficientStockWithoutCreatingPaymentOrCallingStripe() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            int changedProducts = productRepository.decreaseStockIfAvailable(productId, 4L);
            assertThat(changedProducts).isEqualTo(1);
        });
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                UUID.randomUUID().toString());

        var checkoutResult = performCheckout(ownerAuthorization, createPaymentRequest);

        checkoutResult.andExpect(status().isConflict());
        assertPendingOrderWithoutPayment(1L);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectCheckoutForAnotherCustomerWithoutCreatingPaymentOrCallingStripe() throws Exception {
        prepareOrderThroughHttp();
        String anotherCustomerEmail = persistAnotherVerifiedAccount();
        String anotherCustomerAuthorization = loginThroughHttp(anotherCustomerEmail);
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                UUID.randomUUID().toString());

        var checkoutResult = performCheckout(anotherCustomerAuthorization, createPaymentRequest);

        checkoutResult.andExpect(status().isForbidden());
        assertPendingOrderWithoutPayment(5L);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRetryCheckoutAfterStripeConnectionFailureUsingSameAttemptAndProviderIdempotencyKey() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        String idempotencyKey = UUID.randomUUID().toString();
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, idempotencyKey);
        stripeHttpStub.disconnectOn("POST", "/v1/checkout/sessions");

        var failedCheckoutResult = performCheckout(ownerAuthorization, createPaymentRequest);

        failedCheckoutResult.andExpect(status().isBadGateway());
        var uncertainPayments = paymentAttemptRepository.findByOrderId(orderId);
        assertThat(uncertainPayments).hasSize(1);
        UUID paymentId = uncertainPayments.getFirst().getId();
        var uncertainPayment = uncertainPayments.getFirst();
        assertThat(uncertainPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(uncertainPayment.getProviderCheckoutId()).isNull();
        assertThat(uncertainPayment.getIdempotencyKey()).isEqualTo(idempotencyKey);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(3L);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        var originalStripeRequest = stripeHttpStub.awaitRequest();
        assertThat(stripeHttpStub.receivedRequests())
                .allSatisfy(stripeRequest -> assertThat(stripeRequest).isEqualTo(originalStripeRequest));
        stripeHttpStub.drainRequests();
        configureCheckoutCreationResponse();

        var recoveredCheckout = createCheckoutThroughHttp(ownerAuthorization, idempotencyKey);

        assertThat(recoveredCheckout.paymentAttemptId()).isEqualTo(paymentId);
        assertThat(stripeHttpStub.awaitRequest()).isEqualTo(originalStripeRequest);
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectInvalidWebhookSignatureWithoutChangingPaymentOrderOrReservedStock() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        var checkoutResponse = createCheckoutThroughHttp(ownerAuthorization, UUID.randomUUID().toString());
        UUID paymentId = checkoutResponse.paymentAttemptId();
        String webhookPayload = succeededPaymentEvent(paymentId).toString();
        String invalidSignature = signPayload(webhookPayload, "whsec_wrong_secret");
        var originalCheckoutState = readCheckoutSnapshot(paymentId);
        stripeHttpStub.awaitRequest();

        var webhookResult = performWebhook(webhookPayload, invalidSignature);

        webhookResult.andExpect(status().isBadRequest());
        assertThat(readCheckoutSnapshot(paymentId)).isEqualTo(originalCheckoutState);
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldAcknowledgeRepeatedSuccessWebhookWithoutRepeatingPaymentOrStockEffects() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        var checkoutResponse = createCheckoutThroughHttp(ownerAuthorization, UUID.randomUUID().toString());
        UUID paymentId = checkoutResponse.paymentAttemptId();
        String webhookPayload = succeededPaymentEvent(paymentId).toString();
        String signatureHeader = signPayload(webhookPayload, WEBHOOK_SECRET);
        performWebhook(webhookPayload, signatureHeader).andExpect(status().isOk());
        var succeededCheckoutState = readCheckoutSnapshot(paymentId);
        stripeHttpStub.awaitRequest();

        var repeatedWebhookResult = performWebhook(webhookPayload, signatureHeader);

        repeatedWebhookResult.andExpect(status().isOk());
        assertThat(readCheckoutSnapshot(paymentId)).isEqualTo(succeededCheckoutState);
        assertCheckoutState(paymentId, PaymentStatus.SUCCEEDED, OrderStatus.PAID);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldHandleSignedAsyncFailureAndReturnOrderToPendingWithRestoredStock() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        var checkoutResponse = createCheckoutThroughHttp(ownerAuthorization, UUID.randomUUID().toString());
        UUID paymentId = checkoutResponse.paymentAttemptId();
        String webhookPayload = failedAsyncEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(webhookPayload, WEBHOOK_SECRET);
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);
        stripeHttpStub.awaitRequest();

        var webhookResult = performWebhook(webhookPayload, signatureHeader);

        webhookResult.andExpect(status().isOk());
        assertCheckoutState(paymentId, PaymentStatus.FAILED, OrderStatus.PENDING_PAYMENT, 5L);
        var failedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
        assertThat(failedPayment.getFailureCode()).isEqualTo(StripeAsyncPaymentFailure.CODE);
        assertThat(failedPayment.getFailureMessage()).isEqualTo(StripeAsyncPaymentFailure.MESSAGE);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldHandleSignedCheckoutExpirationAndReturnOrderToPendingWithRestoredStock() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        var checkoutResponse = createCheckoutThroughHttp(ownerAuthorization, UUID.randomUUID().toString());
        UUID paymentId = checkoutResponse.paymentAttemptId();
        String webhookPayload = expiredCheckoutEvent(paymentId, CHECKOUT_ID).toString();
        String signatureHeader = signPayload(webhookPayload, WEBHOOK_SECRET);
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);
        stripeHttpStub.awaitRequest();

        var webhookResult = performWebhook(webhookPayload, signatureHeader);

        webhookResult.andExpect(status().isOk());
        assertCheckoutState(paymentId, PaymentStatus.CANCELLED, OrderStatus.PENDING_PAYMENT, 5L);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldCancelCheckoutThroughHttpAfterConfirmingStripeExpirationAndRestoreStockOnce() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        var checkoutResponse = createCheckoutThroughHttp(ownerAuthorization, UUID.randomUUID().toString());
        UUID paymentId = checkoutResponse.paymentAttemptId();
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);
        stripeHttpStub.awaitRequest();

        var cancellationResult = performCancellation(ownerAuthorization, paymentId);

        cancellationResult.andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        var sessionLookupRequest = stripeHttpStub.awaitRequest();
        assertThat(sessionLookupRequest.method()).isEqualTo("GET");
        assertThat(sessionLookupRequest.path()).isEqualTo("/v1/checkout/sessions/" + CHECKOUT_ID);
        var expirationRequest = stripeHttpStub.awaitRequest();
        assertThat(expirationRequest.method()).isEqualTo("POST");
        assertThat(expirationRequest.path()).isEqualTo("/v1/checkout/sessions/" + CHECKOUT_ID + "/expire");
        assertCheckoutState(paymentId, PaymentStatus.CANCELLED, OrderStatus.PENDING_PAYMENT, 5L);
        var cancelledCheckoutState = readCheckoutSnapshot(paymentId);

        var repeatedCancellationResult = performCancellation(ownerAuthorization, paymentId);

        repeatedCancellationResult.andExpect(status().isOk());
        assertThat(readCheckoutSnapshot(paymentId)).isEqualTo(cancelledCheckoutState);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReconcileSuccessfulStripePaymentWhenSuccessWebhookWasNotReceived() throws Exception {
        String ownerAuthorization = prepareOrderThroughHttp();
        var checkoutResponse = createCheckoutThroughHttp(ownerAuthorization, UUID.randomUUID().toString());
        UUID paymentId = checkoutResponse.paymentAttemptId();
        assertCheckoutState(paymentId, PaymentStatus.PROCESSING, OrderStatus.PAYMENT_IN_PROGRESS);
        stripeHttpStub.awaitRequest();
        configureCheckoutLookupResponse("complete", "paid");
        stripeHttpStub.respondTo("GET", "/v1/payment_intents/pi_test_success", 200, """
                {"id":"pi_test_success","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":24600,"currency":"mxn"}
                """);
        checkoutTestClock.advance(Duration.ofMinutes(20));

        paymentReconciliationJob.reconcileProcessingPayments();

        var sessionLookupRequest = stripeHttpStub.awaitRequest();
        assertThat(sessionLookupRequest.method()).isEqualTo("GET");
        assertThat(sessionLookupRequest.path()).isEqualTo("/v1/checkout/sessions/" + CHECKOUT_ID);
        var paymentIntentLookupRequest = stripeHttpStub.awaitRequest();
        assertThat(paymentIntentLookupRequest.method()).isEqualTo("GET");
        assertThat(paymentIntentLookupRequest.path()).isEqualTo("/v1/payment_intents/pi_test_success");
        assertCheckoutState(paymentId, PaymentStatus.SUCCEEDED, OrderStatus.PAID);
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getProviderRef())
                .isEqualTo("pi_test_success");
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    private String loginThroughHttp() throws Exception {
        return loginThroughHttp(email);
    }

    private String loginThroughHttp(String accountEmail) throws Exception {
        var loginRequest = new LoginRequest(accountEmail, PASSWORD);

        var loginResult = mockMvc.perform(post("/api/v1/auth/login")
                .with(fromTestClient())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk()).andReturn();
        var loginResponse = objectMapper.readValue(loginResult.getResponse().getContentAsString(), LoginResponse.class);
        return "Bearer " + loginResponse.accessToken();
    }

    private UUID createOrderThroughHttp(String ownerAuthorization) throws Exception {
        var createOrderRequest = new CreateOrderRequest(customerId, Currency.MXN);

        var orderResult = mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isCreated()).andReturn();
        var orderResponse = objectMapper.readValue(orderResult.getResponse().getContentAsString(), OrderResponse.class);
        return orderResponse.id();
    }

    private void addItemsThroughHttp(String ownerAuthorization) throws Exception {
        var createItemRequest = new CreateOrderItemRequest(productSku, 2L);

        mockMvc.perform(post("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createItemRequest)))
                .andExpect(status().isCreated());
    }

    private void assertCheckoutState(UUID paymentId, PaymentStatus paymentStatus, OrderStatus orderStatus) {
        assertCheckoutState(paymentId, paymentStatus, orderStatus, 3L);
    }

    private void assertCheckoutState(UUID paymentId, PaymentStatus paymentStatus, OrderStatus orderStatus,
            long expectedStock) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            var persistedProduct = productRepository.findById(productId).orElseThrow();

            assertThat(persistedPayment.getStatus()).isEqualTo(paymentStatus);
            assertThat(persistedPayment.getOrderId()).isEqualTo(orderId);
            assertThat(persistedPayment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(persistedPayment.getCurrency()).isEqualTo(Currency.MXN);
            assertThat(persistedPayment.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
            assertThat(persistedOrder.getStatus()).isEqualTo(orderStatus);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            assertThat(persistedOrder.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(persistedProduct.getQuantity()).isEqualTo(expectedStock);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        });
    }

    private String prepareOrderThroughHttp() throws Exception {
        String ownerAuthorization = loginThroughHttp();
        orderId = createOrderThroughHttp(ownerAuthorization);
        addItemsThroughHttp(ownerAuthorization);
        return ownerAuthorization;
    }

    private PaymentCheckoutResponse createCheckoutThroughHttp(String ownerAuthorization, String idempotencyKey)
            throws Exception {
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, idempotencyKey);

        var checkoutResult = performCheckout(ownerAuthorization, createPaymentRequest)
                .andExpect(status().isCreated());
        var checkoutResponse = objectMapper.readValue(
                checkoutResult.andReturn().getResponse().getContentAsString(), PaymentCheckoutResponse.class);

        assertThat(checkoutResponse.provider()).isEqualTo(PaymentProvider.STRIPE);
        assertThat(checkoutResponse.providerCheckoutId()).isEqualTo(CHECKOUT_ID);
        assertThat(checkoutResponse.checkoutUrl()).isEqualTo(CHECKOUT_URL);
        return checkoutResponse;
    }

    private ResultActions performCheckout(String authorization, CreatePaymentAttemptRequest createPaymentRequest)
            throws Exception {
        return mockMvc.perform(post("/api/v1/orders/{orderId}/payments", orderId)
                .with(fromTestClient())
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createPaymentRequest)));
    }

    private ResultActions performWebhook(String webhookPayload, String signatureHeader) throws Exception {
        return mockMvc.perform(post("/api/v1/webhooks/stripe")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Stripe-Signature", signatureHeader)
                .content(webhookPayload));
    }

    private ResultActions performCancellation(String ownerAuthorization, UUID paymentId) throws Exception {
        return mockMvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/cancel", orderId, paymentId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization));
    }

    private String persistAnotherVerifiedAccount() {
        String anotherEmail = UUID.randomUUID() + "@example.com";
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var anotherCustomer = customerRepository.saveAndFlush(new CustomerEntity(anotherEmail, "Another customer"));
            additionalCustomerIds.add(anotherCustomer.getId());
            var anotherAccount = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(anotherCustomer.getId())
                    .email(anotherEmail)
                    .passwordHash(passwordEncoder.encode(PASSWORD))
                    .emailVerified(true)
                    .build());
            additionalAccountIds.add(anotherAccount.getId());
        });
        return anotherEmail;
    }

    private void assertPendingOrderWithoutPayment(long expectedStock) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();

            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            assertThat(persistedOrder.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(expectedStock);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).isEmpty();
        });
    }

    private CheckoutSnapshot readCheckoutSnapshot(UUID paymentId) {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            long persistedStock = productRepository.findById(productId).orElseThrow().getQuantity();
            var items = persistedOrder.getItems().stream()
                    .map(item -> new ItemSnapshot(item.getId(), item.getSku(), item.getQuantity(), item.getUnitPrice(),
                            item.getLineTotal()))
                    .toList();
            return new CheckoutSnapshot(objectMapper.valueToTree(persistedPayment), persistedOrder.getStatus(),
                    persistedOrder.getVersion(), persistedOrder.getAmountTotal(), items, persistedStock);
        });
    }

    private record CheckoutSnapshot(JsonNode payment, OrderStatus orderStatus, Long orderVersion,
            BigDecimal orderTotal, List<ItemSnapshot> items, long stock) {
    }

    private record ItemSnapshot(UUID id, String sku, long quantity, BigDecimal unitPrice, BigDecimal lineTotal) {
    }

    private void configureCheckoutCreationResponse() {
        stripeHttpStub.respondTo(
                "POST",
                "/v1/checkout/sessions",
                200,
                checkoutSessionJson("open", "unpaid"));
    }

    private void configureCheckoutLookupResponse(String status, String paymentStatus) {
        stripeHttpStub.respondTo(
                "GET",
                "/v1/checkout/sessions/" + CHECKOUT_ID,
                200,
                checkoutSessionJson(status, paymentStatus));
    }

    private String checkoutSessionJson(String status, String paymentStatus) {
        return """
                {"id":"%s","object":"checkout.session","url":"%s",
                 "status":"%s","payment_status":"%s","payment_intent":"pi_test_success"}
                """.formatted(CHECKOUT_ID, CHECKOUT_URL, status, paymentStatus);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CheckoutClockConfiguration {
        @Bean
        @Primary
        CheckoutTestClock checkoutTestClock() {
            return new CheckoutTestClock();
        }

    }

    static final class CheckoutTestClock extends Clock {
        private volatile Instant currentTime = Instant.now();

        void reset() {
            currentTime = Instant.now();
        }

        void advance(Duration duration) {
            currentTime = currentTime.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(currentTime, zone);
        }

        @Override
        public Instant instant() {
            return currentTime;
        }
    }

    private RequestPostProcessor fromTestClient() {
        return request -> {
            request.setRemoteAddr(testClientAddress);
            return request;
        };
    }
}
