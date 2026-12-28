package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.refundEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.signPayload;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundEntity;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRepository;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.EntityManager;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "payments.stripe.webhook-secret=whsec_refund_http",
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000",
        "payments.refund-reconciliation.initial-delay=3600000"
})
@Import(StripeHttpTestConfiguration.class)
class StripeRefundHttpIntegrationTest extends PostgresContainer {
    private static final String PASSWORD = "RefundPassword123!";
    private static final String WEBHOOK_SECRET = "whsec_refund_http";
    private static final String WEBHOOK_PATH = "/api/v1/webhooks/stripe";
    private static final String PROVIDER_PAYMENT_REF = "pi_test_success";
    private static final String PROVIDER_REFUND_ID = "re_test_refund";

    @Autowired
    private TestRestTemplate httpClient;
    @Autowired
    private StripeHttpStub stripeHttpStub;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private ProductRepository productRepository;

    private final List<UUID> additionalOrderIds = new ArrayList<>();
    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private UUID orderId;
    private UUID paymentId;
    private UUID productId;
    private String paymentIdempotencyKey;
    private String administratorToken;
    private UserAccountEntity ownerAccount;

    @BeforeEach
    void setUp() {
        stripeHttpStub.reset();
        ownerAccount = persistAccount(UserRole.CUSTOMER);
        var administratorAccount = persistAccount(UserRole.ADMIN);
        administratorToken = loginThroughHttp(administratorAccount.getEmail());
        paymentIdempotencyKey = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var product = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku("REFUND-HTTP-" + UUID.randomUUID())
                    .name("Refund product")
                    .description("Product already purchased")
                    .price(new BigDecimal("123.00"))
                    .currency(Currency.MXN)
                    .quantity(8L)
                    .build());
            productId = product.getId();
            var order = OrderEntity.builder()
                    .customerId(ownerAccount.getCustomerId())
                    .currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku(product.getSku())
                            .description(product.getDescription())
                            .quantity(2L)
                            .unitPrice(product.getPrice())
                            .build())
                    .build();
            order.paymentInProgress();
            order.markAsPaid();
            orderId = orderRepository.saveAndFlush(order).getId();
            paymentId = paymentAttemptRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId)
                    .provider(PaymentProvider.STRIPE)
                    .providerRef(PROVIDER_PAYMENT_REF)
                    .idempotencyKey(paymentIdempotencyKey)
                    .amount(new BigDecimal("246.00"))
                    .currency(Currency.MXN)
                    .status(PaymentStatus.SUCCEEDED)
                    .build()).getId();
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey)
                    .ifPresent(paymentRefundRepository::delete);
            paymentRefundRepository.flush();
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            additionalOrderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            productRepository.deleteById(productId);
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
        });
        additionalOrderIds.clear();
        accountIds.clear();
        customerIds.clear();
    }

    /*
     * Refund requests through HTTP
     */

    @ParameterizedTest
    @CsvSource({ "SUCCEEDED, REFUNDED", "PENDING, PAID", "REQUIRES_ACTION, PAID", "FAILED, PAID", "CANCELLED, PAID" })
    void shouldCreateRefundThroughHttpAndPersistStripeOutcome(RefundStatus refundStatus, OrderStatus orderStatus)
            throws Exception {
        respondWithRefund(refundStatus);

        var refundHttpResponse = requestRefund(administratorToken);

        assertThat(refundHttpResponse.getStatusCode())
                .as("Refund response: %s", refundHttpResponse.getBody()).isEqualTo(HttpStatus.CREATED);
        var refundResponse = objectMapper.readValue(refundHttpResponse.getBody(), PaymentRefundResponse.class);
        var persistedRefund = readRefund();
        assertThat(refundResponse.id()).isEqualTo(persistedRefund.getId());
        assertThat(refundResponse.paymentAttemptId()).isEqualTo(paymentId);
        assertThat(refundResponse.status()).isEqualTo(refundStatus);
        assertThat(refundResponse.amount()).isEqualByComparingTo("246.00");
        assertThat(refundResponse.currency()).isEqualTo(Currency.MXN);
        assertThat(persistedRefund.getStatus()).isEqualTo(refundStatus);
        assertThat(refundResponse.updatedAt()).isEqualTo(persistedRefund.getUpdatedAt());
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        var stripeRequest = stripeHttpStub.awaitRequest();
        assertThat(stripeRequest.path()).isEqualTo("/v1/refunds");
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + refundResponse.id());
        assertThat(stripeRequest.form()).containsEntry("payment_intent", PROVIDER_PAYMENT_REF)
                .containsEntry("metadata[paymentRefundId]", refundResponse.id().toString())
                .doesNotContainKey("amount");
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
        assertPaymentOrderAndStock(orderStatus, PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @CsvSource({ "SUCCEEDED, REFUNDED", "PENDING, PAID" })
    void shouldReturnSameRefundOnRepeatedHttpRequestWithoutCallingStripeAgain(
            RefundStatus refundStatus, OrderStatus orderStatus) throws Exception {
        respondWithRefund(refundStatus);
        var firstHttpResponse = requestRefund(administratorToken);
        var firstRefundResponse = objectMapper.readValue(firstHttpResponse.getBody(), PaymentRefundResponse.class);
        var refundBeforeRepeat = readRefund();
        var orderBeforeRepeat = readOrder();
        stripeHttpStub.drainRequests();

        var repeatedHttpResponse = requestRefund(administratorToken);

        assertThat(repeatedHttpResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var repeatedRefundResponse = objectMapper.readValue(repeatedHttpResponse.getBody(), PaymentRefundResponse.class);
        assertThat(repeatedRefundResponse).isEqualTo(firstRefundResponse);
        assertRefundAndOrderUnchanged(refundBeforeRepeat, orderBeforeRepeat);
        assertPaymentOrderAndStock(orderStatus, PaymentStatus.SUCCEEDED);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectRefundWithoutTokenWithoutCreatingRefundOrCallingStripe() {
        var refundHttpResponse = httpClient.postForEntity(refundPath(orderId, paymentId), null, String.class);

        assertThat(refundHttpResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertNoRefundOrProviderRequest();
    }

    @Test
    void shouldRejectOwnerRequestingRefundWithoutCreatingRefundOrCallingStripe() {
        String ownerToken = loginThroughHttp(ownerAccount.getEmail());

        var refundHttpResponse = requestRefund(ownerToken);

        assertThat(refundHttpResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertNoRefundOrProviderRequest();
    }

    @Test
    void shouldRejectAnotherCustomerRequestingRefundWithoutCreatingRefundOrCallingStripe() {
        var otherCustomerAccount = persistAccount(UserRole.CUSTOMER);
        String otherCustomerToken = loginThroughHttp(otherCustomerAccount.getEmail());

        var refundHttpResponse = requestRefund(otherCustomerToken);

        assertThat(refundHttpResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertNoRefundOrProviderRequest();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = { "CREATED", "PROCESSING", "CANCELLED", "FAILED" })
    void shouldRejectRefundForPaymentThatDidNotSucceedWithoutEffects(PaymentStatus paymentStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.createQuery("update PaymentAttemptEntity payment set payment.status = :status where payment.id = :id")
                    .setParameter("status", paymentStatus)
                    .setParameter("id", paymentId)
                    .executeUpdate();
        });

        var refundHttpResponse = requestRefund(administratorToken);

        assertThat(refundHttpResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey)).isEmpty();
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
        assertPaymentOrderAndStock(OrderStatus.PAID, paymentStatus);
    }

    @Test
    void shouldRejectPaymentFromAnotherOrderWith404WithoutCreatingRefund() {
        UUID anotherOrderId = transactionTemplate.execute(transactionStatus -> {
            var anotherOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(ownerAccount.getCustomerId())
                    .currency(Currency.MXN)
                    .build());
            additionalOrderIds.add(anotherOrder.getId());
            return anotherOrder.getId();
        });

        var refundHttpResponse = sendRefundRequest(anotherOrderId, paymentId, administratorToken);

        assertThat(refundHttpResponse.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNoRefundOrProviderRequest();
    }

    @Test
    void shouldRejectMissingPaymentWith404WithoutCreatingRefund() {
        UUID missingPaymentId = UUID.randomUUID();

        var refundHttpResponse = sendRefundRequest(orderId, missingPaymentId, administratorToken);

        assertThat(refundHttpResponse.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertNoRefundOrProviderRequest();
    }

    @Test
    void shouldKeepCreatedRefundAfterProviderDisconnectionAndReuseItsKeyOnHttpRetry() throws Exception {
        stripeHttpStub.disconnectOn("POST", "/v1/refunds");

        var failedHttpResponse = requestRefund(administratorToken);

        assertThat(failedHttpResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        var preparedRefund = readRefund();
        assertThat(preparedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(preparedRefund.getProviderRefundId()).isNull();
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
        assertThat(stripeHttpStub.drainRequests()).isNotEmpty()
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.idempotencyKey())
                        .isEqualTo("refund:" + preparedRefund.getId()));

        respondWithRefund(RefundStatus.SUCCEEDED);

        var retryHttpResponse = requestRefund(administratorToken);

        assertThat(retryHttpResponse.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        var refundResponse = objectMapper.readValue(retryHttpResponse.getBody(), PaymentRefundResponse.class);
        assertThat(refundResponse.id()).isEqualTo(preparedRefund.getId());
        assertThat(stripeHttpStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + preparedRefund.getId());
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
        assertPaymentOrderAndStock(OrderStatus.REFUNDED, PaymentStatus.SUCCEEDED);
    }

    @Test
    void shouldKeepWebhookSuccessWhenInitialStripeResponseArrivesLaterWithPendingStatus() throws Exception {
        UUID refundId = persistCreatedRefund();
        var webhookEvent = createRefundEvent(refundId, "refund.updated", "succeeded");
        String payload = webhookEvent.toString();
        String signature = signPayload(payload, WEBHOOK_SECRET);
        var webhookHttpResponse = new AtomicReference<ResponseEntity<String>>();
        stripeHttpStub.respondTo("POST", "/v1/refunds", 200, stripeRefundPayload(RefundStatus.PENDING),
                () -> webhookHttpResponse.set(sendWebhook(payload, signature)));

        var refundHttpResponse = requestRefund(administratorToken);

        assertThat(webhookHttpResponse.get()).isNotNull();
        assertThat(webhookHttpResponse.get().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refundHttpResponse.getStatusCode())
                .as("Refund response: %s", refundHttpResponse.getBody()).isEqualTo(HttpStatus.CREATED);
        var refundResponse = objectMapper.readValue(refundHttpResponse.getBody(), PaymentRefundResponse.class);
        assertThat(refundResponse.id()).isEqualTo(refundId);
        assertThat(refundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(stripeHttpStub.drainRequests()).hasSize(1);
        assertPaymentOrderAndStock(OrderStatus.REFUNDED, PaymentStatus.SUCCEEDED);
    }

    /*
     * Signed refund webhooks through HTTP
     */

    @ParameterizedTest
    @CsvSource({ "refund.created, pending, PENDING, PAID", "refund.created, succeeded, SUCCEEDED, REFUNDED",
            "refund.updated, succeeded, SUCCEEDED, REFUNDED", "refund.failed, failed, FAILED, PAID" })
    void shouldApplySignedRefundEventWithoutBearerToken(String eventType, String stripeStatus,
            RefundStatus refundStatus, OrderStatus orderStatus) throws Exception {
        UUID refundId = persistCreatedRefund();
        var webhookEvent = createRefundEvent(refundId, eventType, stripeStatus);

        var webhookHttpResponse = sendSignedWebhook(webhookEvent);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(readRefund().getStatus()).isEqualTo(refundStatus);
        assertThat(readRefund().getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
        assertPaymentOrderAndStock(orderStatus, PaymentStatus.SUCCEEDED);
    }

    @Test
    void shouldCompletePendingRefundThroughWebhookAndAcknowledgeRepeatedSuccessWithoutEffects() throws Exception {
        respondWithRefund(RefundStatus.PENDING);
        var refundHttpResponse = requestRefund(administratorToken);
        assertThat(refundHttpResponse.getStatusCode())
                .as("Refund response: %s", refundHttpResponse.getBody()).isEqualTo(HttpStatus.CREATED);
        var refundResponse = objectMapper.readValue(refundHttpResponse.getBody(), PaymentRefundResponse.class);
        var webhookEvent = createRefundEvent(refundResponse.id(), "refund.updated", "succeeded");
        stripeHttpStub.drainRequests();

        var firstWebhookResponse = sendSignedWebhook(webhookEvent);

        assertThat(firstWebhookResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertPaymentOrderAndStock(OrderStatus.REFUNDED, PaymentStatus.SUCCEEDED);
        var refundBeforeRepeat = readRefund();
        var orderBeforeRepeat = readOrder();

        var repeatedWebhookResponse = sendSignedWebhook(webhookEvent);

        assertThat(repeatedWebhookResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertRefundAndOrderUnchanged(refundBeforeRepeat, orderBeforeRepeat);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
        assertPaymentOrderAndStock(OrderStatus.REFUNDED, PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void shouldAcknowledgeDelayedRefundEventAfterSuccessWithoutRevertingOrder(String delayedStatus) throws Exception {
        UUID refundId = persistCreatedRefund();
        sendSignedWebhook(createRefundEvent(refundId, "refund.updated", "succeeded"));
        var refundBeforeEvent = readRefund();
        var orderBeforeEvent = readOrder();
        var delayedWebhook = createRefundEvent(refundId, "refund.updated", delayedStatus);

        var webhookHttpResponse = sendSignedWebhook(delayedWebhook);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertRefundAndOrderUnchanged(refundBeforeEvent, orderBeforeEvent);
        assertPaymentOrderAndStock(OrderStatus.REFUNDED, PaymentStatus.SUCCEEDED);
    }

    @Test
    void shouldRestorePaidOrderWhenSucceededRefundLaterFailsAndIgnoreRepeatedFailure() throws Exception {
        UUID refundId = persistCreatedRefund();
        sendSignedWebhook(createRefundEvent(refundId, "refund.updated", "succeeded"));
        var failedWebhook = createRefundEvent(refundId, "refund.failed", "failed");

        var webhookHttpResponse = sendSignedWebhook(failedWebhook);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(readRefund().getFailureReason()).isEqualTo("declined");
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
        var refundBeforeRepeat = readRefund();
        var orderBeforeRepeat = readOrder();

        var repeatedHttpResponse = sendSignedWebhook(failedWebhook);

        assertThat(repeatedHttpResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertRefundAndOrderUnchanged(refundBeforeRepeat, orderBeforeRepeat);
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectRefundWebhookWithInvalidSignatureWithoutChanges() throws Exception {
        UUID refundId = persistCreatedRefund();
        var webhookEvent = createRefundEvent(refundId, "refund.updated", "succeeded");
        String payload = webhookEvent.toString();
        String invalidSignature = signPayload(payload, "whsec_another_endpoint");
        var refundBeforeEvent = readRefund();
        var orderBeforeEvent = readOrder();

        var webhookHttpResponse = sendWebhook(payload, invalidSignature);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertRefundAndOrderUnchanged(refundBeforeEvent, orderBeforeEvent);
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "not-a-uuid" })
    void shouldRejectRefundWebhookWithInvalidMetadataWithoutChanges(String metadataId) throws Exception {
        UUID refundId = persistCreatedRefund();
        var webhookEvent = createRefundEvent(refundId, "refund.updated", "succeeded");
        ((ObjectNode) webhookEvent.at("/data/object/metadata")).put("paymentRefundId", metadataId);
        var refundBeforeEvent = readRefund();
        var orderBeforeEvent = readOrder();

        var webhookHttpResponse = sendSignedWebhook(webhookEvent);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertRefundAndOrderUnchanged(refundBeforeEvent, orderBeforeEvent);
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @CsvSource({ "payment_intent, pi_another_payment", "id, re_another_refund", "amount, 100", "currency, usd" })
    void shouldRejectMismatchedRefundWebhookWithoutChangingConfirmedState(String field, String value) throws Exception {
        UUID refundId = persistCreatedRefund();
        sendSignedWebhook(createRefundEvent(refundId, "refund.updated", "succeeded"));
        var webhookEvent = createRefundEvent(refundId, "refund.updated", "pending");
        ((ObjectNode) webhookEvent.get("data").get("object")).put(field, value);
        var refundBeforeEvent = readRefund();
        var orderBeforeEvent = readOrder();

        var webhookHttpResponse = sendSignedWebhook(webhookEvent);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertRefundAndOrderUnchanged(refundBeforeEvent, orderBeforeEvent);
        assertPaymentOrderAndStock(OrderStatus.REFUNDED, PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @ValueSource(strings = { "id", "payment_intent", "amount", "currency" })
    void shouldRejectRefundWebhookWithMissingFieldsWithoutChanges(String field) throws Exception {
        UUID refundId = persistCreatedRefund();
        var webhookEvent = createRefundEvent(refundId, "refund.updated", "succeeded");
        ((ObjectNode) webhookEvent.at("/data/object")).remove(field);
        var refundBeforeEvent = readRefund();
        var orderBeforeEvent = readOrder();

        var webhookHttpResponse = sendSignedWebhook(webhookEvent);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertRefundAndOrderUnchanged(refundBeforeEvent, orderBeforeEvent);
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
    }

    @Test
    void shouldRejectUnknownRefundMetadataWith404WithoutChangingExistingRefund() throws Exception {
        persistCreatedRefund();
        var webhookEvent = createRefundEvent(UUID.randomUUID(), "refund.updated", "succeeded");
        var refundBeforeEvent = readRefund();
        var orderBeforeEvent = readOrder();

        var webhookHttpResponse = sendSignedWebhook(webhookEvent);

        assertThat(webhookHttpResponse.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertRefundAndOrderUnchanged(refundBeforeEvent, orderBeforeEvent);
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
    }

    private UserAccountEntity persistAccount(UserRole role) {
        return transactionTemplate.execute(transactionStatus -> {
            String email = UUID.randomUUID() + "@example.com";
            var customer = customerRepository.saveAndFlush(new CustomerEntity(email, "Refund HTTP customer"));
            customerIds.add(customer.getId());
            var account = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customer.getId())
                    .email(email)
                    .passwordHash(passwordEncoder.encode(PASSWORD))
                    .role(role)
                    .build());
            accountIds.add(account.getId());
            return account;
        });
    }

    private String loginThroughHttp(String email) {
        var loginRequest = new LoginRequest(email, PASSWORD);
        var loginResponse = httpClient.postForEntity("/api/v1/auth/login", loginRequest, LoginResponse.class);
        assertThat(loginResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(loginResponse.getBody()).isNotNull();
        return loginResponse.getBody().accessToken();
    }

    private ResponseEntity<String> requestRefund(String accessToken) {
        return sendRefundRequest(orderId, paymentId, accessToken);
    }

    private ResponseEntity<String> sendRefundRequest(UUID requestedOrderId, UUID requestedPaymentId, String accessToken) {
        var httpHeaders = new HttpHeaders();
        httpHeaders.setBearerAuth(accessToken);
        return httpClient.exchange(refundPath(requestedOrderId, requestedPaymentId), HttpMethod.POST,
                new HttpEntity<Void>(httpHeaders), String.class);
    }

    private String refundPath(UUID requestedOrderId, UUID requestedPaymentId) {
        return "/api/v1/orders/" + requestedOrderId + "/payments/" + requestedPaymentId + "/refunds";
    }

    private UUID persistCreatedRefund() {
        return transactionTemplate.execute(transactionStatus -> {
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            return paymentRefundRepository.saveAndFlush(PaymentRefundEntity.builder()
                    .paymentAttempt(payment)
                    .idempotencyKey(paymentIdempotencyKey)
                    .build()).getId();
        });
    }

    private ObjectNode createRefundEvent(UUID refundId, String eventType, String status) throws Exception {
        var webhookEvent = refundEvent(refundId, eventType);
        var stripeRefund = (ObjectNode) webhookEvent.at("/data/object");
        stripeRefund.put("status", status);
        stripeRefund.put("failure_reason", "declined");
        return webhookEvent;
    }

    private ResponseEntity<String> sendSignedWebhook(ObjectNode webhookEvent) throws Exception {
        String payload = webhookEvent.toString();
        return sendWebhook(payload, signPayload(payload, WEBHOOK_SECRET));
    }

    private ResponseEntity<String> sendWebhook(String payload, String signature) {
        var httpHeaders = new HttpHeaders();
        httpHeaders.setContentType(MediaType.APPLICATION_JSON);
        httpHeaders.set("Stripe-Signature", signature);
        return httpClient.postForEntity(WEBHOOK_PATH, new HttpEntity<>(payload, httpHeaders), String.class);
    }

    private PaymentRefundEntity readRefund() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            return paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey).orElseThrow();
        });
    }

    private OrderEntity readOrder() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            return orderRepository.findById(orderId).orElseThrow();
        });
    }

    private void assertNoRefundOrProviderRequest() {
        assertThat(paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey)).isEmpty();
        assertThat(stripeHttpStub.receivedRequests()).isEmpty();
        assertPaymentOrderAndStock(OrderStatus.PAID, PaymentStatus.SUCCEEDED);
    }

    private void assertPaymentOrderAndStock(OrderStatus orderStatus, PaymentStatus paymentStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var order = orderRepository.findById(orderId).orElseThrow();
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            assertThat(order.getStatus()).isEqualTo(orderStatus);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(order.getItems()).hasSize(1);
            assertThat(order.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(payment.getStatus()).isEqualTo(paymentStatus);
            assertThat(payment.getProviderRef()).isEqualTo(PROVIDER_PAYMENT_REF);
            assertThat(payment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(8L);
        });
    }

    private void assertRefundAndOrderUnchanged(PaymentRefundEntity previousRefund, OrderEntity previousOrder) {
        var persistedRefund = readRefund();
        var persistedOrder = readOrder();
        assertThat(persistedRefund.getId()).isEqualTo(previousRefund.getId());
        assertThat(persistedRefund.getStatus()).isEqualTo(previousRefund.getStatus());
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(previousRefund.getProviderRefundId());
        assertThat(persistedRefund.getVersion()).isEqualTo(previousRefund.getVersion());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(previousRefund.getUpdatedAt());
        assertThat(persistedOrder.getStatus()).isEqualTo(previousOrder.getStatus());
        assertThat(persistedOrder.getVersion()).isEqualTo(previousOrder.getVersion());
        assertThat(persistedOrder.getUpdatedAt()).isEqualTo(previousOrder.getUpdatedAt());
    }

    private void respondWithRefund(RefundStatus refundStatus) {
        stripeHttpStub.respondTo("POST", "/v1/refunds", 200, stripeRefundPayload(refundStatus));
    }

    private String stripeRefundPayload(RefundStatus refundStatus) {
        return """
                {"id":"%s","object":"refund","payment_intent":"%s", "status":"%s",
                 "amount":24600,"currency":"mxn","failure_reason":"declined"}
                """.formatted(PROVIDER_REFUND_ID, PROVIDER_PAYMENT_REF, refundStatus.getName());
    }
}
