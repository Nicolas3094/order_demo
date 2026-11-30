package com.orders.messages.orders_demo.app.payment.internal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

import com.orders.messages.orders_demo.app.security.AdminHttpTestConfiguration;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.*;
import com.orders.messages.orders_demo.app.payment.api.*;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;

@AutoConfigureMockMvc
@Import(AdminHttpTestConfiguration.class)
class PaymentControllerIntegrationTest extends PostgresContainer {
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private PaymentAttemptRepository paymentRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;

    private final List<UUID> paymentIds = new ArrayList<>();
    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> reservationProductIds = new ArrayList<>();
    private final List<UUID> accountIds = new ArrayList<>();

    @Autowired
    private ProductRepository productRepository;
    private static final String BASE_PATH = "/api/v1/orders/{orderId}/payments";
    private static final String SKU = "product-sku";
    private static final String PASSWORD = "strong-password";
    private static final BigDecimal UNIT_PRICE = new BigDecimal("123.00");

    private String email;

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(status -> {
            paymentIds.forEach(paymentRepository::deleteById);
            paymentRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            reservationProductIds.forEach(productRepository::deleteById);
            productRepository.flush();
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
        });
        paymentIds.clear();
        orderIds.clear();
        customerIds.clear();
        reservationProductIds.clear();
        accountIds.clear();
    }

    @BeforeEach
    void setup() {
        persistProduct(SKU, UNIT_PRICE, 10L);
        email = UUID.randomUUID() + "@email.com";
    }

    @Test
    void shouldCreatePaymentThroughHttpAndReturn201WithPersistedOrderAmount() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);
        String key = UUID.randomUUID().toString();

        UUID paymentId = createPaymentThroughHttp(orderId, account, key);

        transactionTemplate.executeWithoutResult(status -> {
            PaymentAttemptEntity payment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(payment.getOrderId()).isEqualTo(orderId);
            assertThat(payment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(payment.getProvider()).isEqualTo(PaymentProvider.STRIPE);
            assertThat(payment.getIdempotencyKey()).isEqualTo(key);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CREATED);
        });
    }

    @Test
    void shouldReusePaymentThroughHttpForRepeatedIdempotencyKey() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);
        String key = UUID.randomUUID().toString();

        UUID firstId = createPaymentThroughHttp(orderId, account, key);
        UUID repeatedId = createPaymentThroughHttp(orderId, account, key);

        assertThat(repeatedId).isEqualTo(firstId);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldListPersistedPaymentsThroughHttpAndReturn200WithJsonArray() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        UUID firstId = persistPayment(orderId, PaymentStatus.CREATED);
        UUID secondId = persistPayment(orderId, PaymentStatus.FAILED);
        persistPayment(persistOrder(account.getCustomerId()), PaymentStatus.CREATED);

        mockMvc.perform(get(BASE_PATH, orderId))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[*].id", containsInAnyOrder(firstId.toString(), secondId.toString())));
    }

    @Test
    void shouldGetPersistedPaymentThroughHttpAndReturn200WithMatchingJson() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        UUID paymentId = persistPayment(orderId, PaymentStatus.CREATED);

        mockMvc.perform(get(BASE_PATH + "/{paymentId}", orderId, paymentId))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.provider").value("STRIPE"))
                .andExpect(jsonPath("$.amount").value(247.00))
                .andExpect(jsonPath("$.status").value("CREATED"));
    }

    @Test
    void shouldStartProcessingThroughHttpAndReturn200WithPersistedStatus() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        markPaymentInProgress(orderId);
        UUID paymentId = persistPayment(orderId, PaymentStatus.CREATED);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/processing", orderId, paymentId))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.status").value("PROCESSING"));

        transactionTemplate.executeWithoutResult(status -> {
            var payment = paymentRepository.findById(paymentId).orElseThrow();

            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        });
    }

    @Test
    void shouldMarkPaymentSucceededThroughHttpAndPersistPaymentAndOrderStatuses() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        markPaymentInProgress(orderId);
        UUID paymentId = persistPayment(orderId, PaymentStatus.PROCESSING);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/succeeded", orderId, paymentId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentSucceededRequest("provider-ref-123"))))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.providerRef").value("provider-ref-123"));

        transactionTemplate.executeWithoutResult(status -> {
            PaymentAttemptEntity payment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(payment.getProviderRef()).isEqualTo("provider-ref-123");
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        });
    }

    @Test
    void shouldMarkPaymentFailedThroughHttpAndPersistFailureDetails() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        markPaymentInProgress(orderId);
        UUID paymentId = persistPayment(orderId, PaymentStatus.PROCESSING);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/failed", orderId, paymentId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentFailedRequest(402, "Payment declined."))))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value(402))
                .andExpect(jsonPath("$.failureMessage").value("Payment declined."));

        transactionTemplate.executeWithoutResult(status -> {
            PaymentAttemptEntity payment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(payment.getFailureCode()).isEqualTo(402);
            assertThat(payment.getFailureMessage()).isEqualTo("Payment declined.");
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
        });
    }

    @Test
    void shouldCancelPaymentThroughHttpAndPersistCancelledStatus() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        markPaymentInProgress(orderId);
        UUID paymentId = persistPayment(orderId, PaymentStatus.CREATED);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/cancel", orderId, paymentId))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        transactionTemplate.executeWithoutResult(status -> {
            PaymentAttemptEntity payment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
        });
    }

    @Test
    void shouldRejectInvalidPaymentRequestWith400AndErrorJsonWithoutPersistedChanges() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        long initialCount = paymentRepository.count();

        mockMvc.perform(post(BASE_PATH, orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, " "))))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Payment must have idempotency key."));

        assertThat(paymentRepository.count()).isEqualTo(initialCount);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldReturn404WithErrorJsonWhenPaymentDoesNotExist() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());

        performGetPayment(orderId)
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.message").value("Payment attempt not found."));
    }

    @Test
    void shouldReturn409WithErrorJsonForInvalidPaymentTransition() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        markPaymentInProgress(orderId);
        UUID paymentId = persistPayment(orderId, PaymentStatus.CANCELLED);

        performProcessingPayment(orderId, paymentId)
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Only created payments can start processing."));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
    }

    @Test
    void shouldRejectNewPaymentForBlockedCustomerWith409WithoutChangingOrder() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);
        blockCustomerForOrder(orderId);
        long initialCount = paymentRepository.count();
        var request = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());

        performCreatePayment(orderId, account, request)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Blocked customers cannot start payments."));

        assertThat(paymentRepository.count()).isEqualTo(initialCount);
        assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldRejectProcessingWhenCustomerWasBlockedAfterPaymentCreation() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);

        UUID paymentId = createPaymentThroughHttp(orderId, account, UUID.randomUUID().toString());
        blockCustomerForOrder(orderId);
        Long version = orderRepository.findById(orderId).orElseThrow().getVersion();
        performProcessingPayment(orderId, paymentId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Blocked customers cannot start payments."));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CREATED);
        var order = orderRepository.findById(orderId).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(order.getVersion()).isEqualTo(version);
    }

    @Test
    void shouldReuseExistingPaymentEvenIfCustomerWasBlockedAfterCreation() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);
        String key = UUID.randomUUID().toString();

        UUID paymentId = createPaymentThroughHttp(orderId, account, key);
        blockCustomerForOrder(orderId);
        UUID repeatedId = createPaymentThroughHttp(orderId, account, key);

        assertThat(repeatedId).isEqualTo(paymentId);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
    }

    @Test
    void shouldAllowSucceededNotificationForBlockedCustomerWithExistingPayment() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);

        UUID paymentId = createPaymentThroughHttp(orderId, account, UUID.randomUUID().toString());
        performProcessingPayment(orderId, paymentId).andExpect(status().isOk());
        blockCustomerForOrder(orderId);
        performSucceedPayment(orderId, paymentId, new PaymentSucceededRequest("blocked-customer-ref"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void shouldAllowFailedNotificationForBlockedCustomerWithExistingPayment() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);

        UUID paymentId = createPaymentThroughHttp(orderId, account, UUID.randomUUID().toString());
        performProcessingPayment(orderId, paymentId).andExpect(status().isOk());
        blockCustomerForOrder(orderId);
        performFailedPayment(orderId, paymentId, new PaymentFailedRequest(402, "Declined"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldAllowCancelledNotificationForBlockedCustomerWithExistingPayment() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);

        UUID paymentId = createPaymentThroughHttp(orderId, account, UUID.randomUUID().toString());
        performProcessingPayment(orderId, paymentId).andExpect(status().isOk());
        blockCustomerForOrder(orderId);
        performCancelPayment(orderId, paymentId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldRejectPaymentForEmptyOrderWithoutPersistedChanges() throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        var initialVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        String key = UUID.randomUUID().toString();
        var request = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, key);

        performCreatePayment(orderId, account, request)
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message")
                        .value("Order must contain items and have a positive total to start payment."));

        transactionTemplate.executeWithoutResult(status -> {
            var order = orderRepository.findById(orderId).orElseThrow();

            assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(order.getVersion()).isEqualTo(initialVersion);
            assertThat(order.getItems()).isEmpty();
            assertThat(order.getAmountTotal()).isEqualByComparingTo("0");
            assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
            assertThat(paymentRepository.findByIdempotencyKey(key)).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = { "0.00", "-1.00" })
    void shouldRejectPaymentForNonPositiveOrderTotalWithoutPersistedChanges(String total) throws Exception {
        var account = persistAccount();
        UUID orderId = persistOrder(account.getCustomerId());
        persistOrderItem(orderId, 2L);
        // Simulate inconsistent persisted data while retaining the order item.
        transactionTemplate.executeWithoutResult(status -> entityManager
                .createNativeQuery("UPDATE orders SET amount_total = :total WHERE id = :id")
                .setParameter("total", new BigDecimal(total)).setParameter("id", orderId).executeUpdate());

        var initialVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        String key = UUID.randomUUID().toString();
        var request = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, key);

        performCreatePayment(orderId, account, request)
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message")
                        .value("Order must contain items and have a positive total to start payment."));

        transactionTemplate.executeWithoutResult(status -> {
            var order = orderRepository.findById(orderId).orElseThrow();

            assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(order.getVersion()).isEqualTo(initialVersion);
            assertThat(order.getItems()).hasSize(1);
            assertThat(order.getAmountTotal()).isEqualByComparingTo(total);
            assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
            assertThat(paymentRepository.findByIdempotencyKey(key)).isEmpty();
        });
    }

    private void blockCustomerForOrder(UUID orderId) {
        transactionTemplate.executeWithoutResult(status -> {
            UUID customerId = orderRepository.findById(orderId).orElseThrow().getCustomerId();
            var customer = customerRepository.findById(customerId).orElseThrow();
            customer.deactivate();
            customerRepository.saveAndFlush(customer);
        });
    }

    private UserAccountEntity persistAccount() {
        UUID customerId = persistCustomer();

        return transactionTemplate.execute(status -> {
            var persistAccount = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customerId)
                    .email(email)
                    .passwordHash(PASSWORD)
                    .emailVerified(true)
                    .build());

            accountIds.add(persistAccount.getId());

            return persistAccount;
        });
    }

    private UUID persistCustomer() {
        return transactionTemplate.execute(status -> {
            UUID customerId = customerRepository
                    .saveAndFlush(new CustomerEntity(email, "Test Customer")).getId();
            customerIds.add(customerId);
            return customerId;
        });
    }

    private UUID persistProduct(String sku, BigDecimal price, Long stock) {
        return transactionTemplate.execute(status -> {
            ProductEntity persistedProduct = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku(sku)
                    .name(UUID.randomUUID().toString())
                    .description(UUID.randomUUID().toString())
                    .price(price)
                    .quantity(stock)
                    .build());
            reservationProductIds.add(persistedProduct.getId());
            return persistedProduct.getId();
        });
    }

    private UUID persistOrder(UUID customerId) {
        return transactionTemplate.execute(status -> {
            UUID orderId = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(customerId)
                    .build()).getId();
            orderIds.add(orderId);
            return orderId;
        });
    }

    private UUID persistOrderItem(UUID orderId, Long quantity) {
        return transactionTemplate.execute(status -> {
            var order = orderRepository.findById(orderId).orElseThrow();

            order.addItem(OrderItemEntity.builder()
                    .sku(SKU)
                    .description(UUID.randomUUID().toString())
                    .unitPrice(UNIT_PRICE)
                    .quantity(quantity)
                    .build());

            var persistedOrder = orderRepository.saveAndFlush(order);

            return persistedOrder.getItems().stream().filter(item -> item.getSku().equals(SKU)).findFirst()
                    .orElseThrow().getId();
        });
    }

    private UUID persistPayment(UUID orderId, PaymentStatus paymentStatus) {
        return transactionTemplate.execute(status -> {
            UUID id = paymentRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId).amount(new BigDecimal("247.00"))
                    .provider(PaymentProvider.STRIPE).status(paymentStatus).build()).getId();
            paymentIds.add(id);
            return id;
        });
    }

    private void markPaymentInProgress(UUID orderId) {
        transactionTemplate.executeWithoutResult(status -> {
            var order = orderRepository.findById(orderId).orElseThrow();
            order.paymentInProgress();
            orderRepository.saveAndFlush(order);
        });
    }

    private ResultActions performGetPayment(UUID orderId) throws Exception {
        return mockMvc.perform(get(BASE_PATH + "/{paymentId}", orderId, UUID.randomUUID()));
    }

    private ResultActions performProcessingPayment(UUID orderId, UUID paymentId) throws Exception {
        return mockMvc.perform(patch(BASE_PATH + "/{paymentId}/processing", orderId, paymentId));
    }

    private ResultActions performFailedPayment(UUID orderId, UUID paymentId, PaymentFailedRequest request)
            throws Exception {
        return mockMvc.perform(
                patch(BASE_PATH + "/{paymentId}/failed", orderId, paymentId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)));
    }

    private ResultActions performSucceedPayment(UUID orderId, UUID paymentId, PaymentSucceededRequest request)
            throws Exception {
        return mockMvc.perform(
                patch(BASE_PATH + "/{paymentId}/succeeded", orderId, paymentId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)));
    }

    private ResultActions performCancelPayment(UUID orderId, UUID paymentId)
            throws Exception {
        return mockMvc.perform(
                patch(BASE_PATH + "/{paymentId}/cancel", orderId, paymentId)
                        .contentType(MediaType.APPLICATION_JSON));
    }

    private ResultActions performCreatePayment(
            UUID orderId,
            UserAccountEntity accountEntity,
            CreatePaymentAttemptRequest request)
            throws Exception {
        var authenticatedOwner = new AuthenticatedUser(
                accountEntity.getId(),
                accountEntity.getCustomerId(),
                email,
                UserRole.CUSTOMER, true);
        var ownerAuthentication = new UsernamePasswordAuthenticationToken(
                authenticatedOwner,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_CUSTOMER")));

        return mockMvc.perform(post(BASE_PATH, orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .with(authentication(ownerAuthentication))
                .content(objectMapper.writeValueAsString(request)));
    }

    private UUID createPaymentThroughHttp(UUID orderId, UserAccountEntity accountEntity, String key) throws Exception {

        var result = performCreatePayment(
                orderId, accountEntity, new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, key))
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.amount").value(246.00))
                .andExpect(jsonPath("$.provider").value("STRIPE"))
                .andExpect(jsonPath("$.status").value("CREATED"))
                .andExpect(jsonPath("$.idempotencyKey").value(key))
                .andReturn();
        UUID id = UUID.fromString(objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asText());
        if (!paymentIds.contains(id)) {
            paymentIds.add(id);
        }
        return id;
    }
}
