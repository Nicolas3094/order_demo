package com.orders.messages.orders_demo.app.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderItemEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentFailedRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentSucceededRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

@AutoConfigureMockMvc
class PaymentAccessIntegrationTest extends PostgresContainer {
    private static final String BASE_PATH = "/api/v1/orders/{orderId}/payments";
    private static final BigDecimal UNIT_PRICE = new BigDecimal("123.00");
    private static final String ACCESS_DENIED_MESSAGE = "You do not have permission to access this customer's resources.";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private AccessTokenService accessTokenService;
    @Autowired
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Autowired
    private PaymentAttemptService paymentAttemptService;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> productIds = new ArrayList<>();

    private UserAccountEntity ownerAccount;
    private UserAccountEntity otherCustomerAccount;
    private String ownerAuthorization;
    private String otherCustomerAuthorization;
    private String adminAuthorization;
    private UUID orderId;
    private UUID productId;
    private String productSku;

    @BeforeEach
    void setUp() {
        ownerAccount = persistAccount(UserRole.CUSTOMER);
        otherCustomerAccount = persistAccount(UserRole.CUSTOMER);
        var adminAccount = persistAccount(UserRole.ADMIN);
        ownerAuthorization = createBearerAuthorization(ownerAccount);
        otherCustomerAuthorization = createBearerAuthorization(otherCustomerAccount);
        adminAuthorization = createBearerAuthorization(adminAccount);
        persistProduct();
        orderId = persistOrderWithItems(ownerAccount.getCustomerId());
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            orderIds.forEach(persistedOrderId -> paymentAttemptRepository.deleteAll(
                    paymentAttemptRepository.findByOrderId(persistedOrderId)));
            paymentAttemptRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            productIds.forEach(productRepository::deleteById);
            productRepository.flush();
        });
    }

    /*
     * Create payment
     */

    @Test
    void shouldAllowOwnerCreatingPaymentWithRealTokenAndReserveStock() throws Exception {
        var createPaymentRequest = createPaymentAttemptRequest();

        mockMvc.perform(post(BASE_PATH, orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createPaymentRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.amount").value(246.00));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedPayments = paymentAttemptRepository.findByOrderId(orderId);
            assertThat(persistedPayments).hasSize(1);
            assertThat(persistedPayments.getFirst().getStatus()).isEqualTo(PaymentStatus.CREATED);
            assertThat(persistedPayments.getFirst().getIdempotencyKey())
                    .isEqualTo(createPaymentRequest.idempotencyKey());
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(8L);
        });
    }

    @Test
    void shouldRejectAnotherCustomerCreatingPaymentWithoutChangingOrderPaymentsOrStock() throws Exception {
        var initialCheckoutState = readCheckoutState(orderId);
        var createPaymentRequest = createPaymentAttemptRequest();

        mockMvc.perform(post(BASE_PATH, orderId)
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createPaymentRequest)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ACCESS_DENIED_MESSAGE));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
        assertThat(paymentAttemptRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey())).isEmpty();
    }

    @Test
    void shouldRejectAdministratorWhoDoesNotOwnOrderCreatingPaymentWithoutChangingOrderPaymentsOrStock()
            throws Exception {
        var initialCheckoutState = readCheckoutState(orderId);
        var createPaymentRequest = createPaymentAttemptRequest();

        mockMvc.perform(post(BASE_PATH, orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createPaymentRequest)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ACCESS_DENIED_MESSAGE));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
        assertThat(paymentAttemptRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey())).isEmpty();
    }

    /*
     * Read payments
     */

    @Test
    void shouldAllowOwnerListingPaymentsWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(get(BASE_PATH, orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(paymentResponse.paymentAttemptId().toString()));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectAnotherCustomerListingPaymentsWithRealToken() throws Exception {
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(get(BASE_PATH, orderId)
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowAdministratorListingPaymentsWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(get(BASE_PATH, orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(paymentResponse.paymentAttemptId().toString()));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowOwnerReadingPaymentWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(get(BASE_PATH + "/{paymentId}", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentResponse.paymentAttemptId().toString()));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectAnotherCustomerReadingPaymentWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(get(BASE_PATH + "/{paymentId}", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowAdministratorReadingPaymentWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(get(BASE_PATH + "/{paymentId}", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(paymentResponse.paymentAttemptId().toString()));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    /*
     * Cancel payment
     */

    @Test
    void shouldRejectAnotherCustomerCancellingPaymentWithoutChangingPaymentOrderOrReservedStock() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/cancel", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ACCESS_DENIED_MESSAGE));

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowOwnerCancellingPaymentAndRestoreReservedStock() throws Exception {
        var paymentResponse = createPaymentForOwner();

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/cancel", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(paymentAttemptRepository.findById(paymentResponse.paymentAttemptId()).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.CANCELLED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(orderRepository.findById(orderId).orElseThrow().getAmountTotal())
                    .isEqualByComparingTo("246.00");
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
        });
    }

    @Test
    void shouldAllowAdministratorCancellingPaymentAndRestoreReservedStock() throws Exception {
        var paymentResponse = createPaymentForOwner();

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/cancel", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(paymentAttemptRepository.findById(paymentResponse.paymentAttemptId()).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.CANCELLED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(orderRepository.findById(orderId).orElseThrow().getAmountTotal())
                    .isEqualByComparingTo("246.00");
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
        });
    }

    /*
     * Manual state transitions
     */

    @Test
    void shouldRejectOwnerStartingProcessingWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/processing", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectAnotherCustomerStartingProcessingWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/processing", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowAdministratorStartingProcessingWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/processing", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSING"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(paymentAttemptRepository.findById(paymentResponse.paymentAttemptId()).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.PROCESSING);
        });
    }

    @Test
    void shouldRejectOwnerMarkingPaymentSucceededWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        paymentAttemptTransitionService.startProcessing(orderId, paymentResponse.paymentAttemptId());
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/succeeded", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentSucceededRequest("provider-" + UUID.randomUUID()))))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectAnotherCustomerMarkingPaymentSucceededWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        paymentAttemptTransitionService.startProcessing(orderId, paymentResponse.paymentAttemptId());
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/succeeded", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentSucceededRequest("provider-" + UUID.randomUUID()))))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowAdministratorMarkingPaymentSucceededWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        paymentAttemptTransitionService.startProcessing(orderId, paymentResponse.paymentAttemptId());

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/succeeded", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentSucceededRequest("provider-" + UUID.randomUUID()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(paymentAttemptRepository.findById(paymentResponse.paymentAttemptId()).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.SUCCEEDED);
        });
    }

    @Test
    void shouldRejectOwnerMarkingPaymentFailedWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        paymentAttemptTransitionService.startProcessing(orderId, paymentResponse.paymentAttemptId());
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/failed", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentFailedRequest(402, "Declined"))))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRejectAnotherCustomerMarkingPaymentFailedWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        paymentAttemptTransitionService.startProcessing(orderId, paymentResponse.paymentAttemptId());
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/failed", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, otherCustomerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentFailedRequest(402, "Declined"))))
                .andExpect(status().isForbidden());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldAllowAdministratorMarkingPaymentFailedWithRealToken() throws Exception {
        var paymentResponse = createPaymentForOwner();
        paymentAttemptTransitionService.startProcessing(orderId, paymentResponse.paymentAttemptId());

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/failed", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new PaymentFailedRequest(402, "Declined"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(paymentAttemptRepository.findById(paymentResponse.paymentAttemptId()).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.FAILED);
        });
    }

    /*
     * Payment-order association and token validity
     */

    @Test
    void shouldRejectReadingAnotherOrdersPaymentUnderOwnedOrderPath() throws Exception {
        var ownerPaymentResponse = createPaymentForOwner();
        UUID anotherOrderId = persistOrderWithItems(otherCustomerAccount.getCustomerId());
        var anotherPaymentResponse = paymentAttemptService.initializeCheckout(
                anotherOrderId, createPaymentAttemptRequest());
        var initialOwnerCheckoutState = readCheckoutState(orderId);
        var initialOtherCheckoutState = readCheckoutState(anotherOrderId);

        mockMvc.perform(get(BASE_PATH + "/{paymentId}", orderId, anotherPaymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isNotFound());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialOwnerCheckoutState);
        assertThat(readCheckoutState(anotherOrderId)).isEqualTo(initialOtherCheckoutState);
        assertThat(paymentAttemptRepository.findById(ownerPaymentResponse.paymentAttemptId())).isPresent();
    }

    @Test
    void shouldRejectCancellingAnotherOrdersPaymentUnderOwnedOrderPathWithoutRestoringStock() throws Exception {
        createPaymentForOwner();
        UUID anotherOrderId = persistOrderWithItems(otherCustomerAccount.getCustomerId());
        var anotherPaymentResponse = paymentAttemptService.initializeCheckout(anotherOrderId,
                createPaymentAttemptRequest());
        var initialOwnerCheckoutState = readCheckoutState(orderId);
        var initialOtherCheckoutState = readCheckoutState(anotherOrderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/cancel", orderId, anotherPaymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isNotFound());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialOwnerCheckoutState);
        assertThat(readCheckoutState(anotherOrderId)).isEqualTo(initialOtherCheckoutState);
    }

    @Test
    void shouldRejectBlockedOwnersRealTokenWithoutChangingPaymentOrderOrStock() throws Exception {
        var paymentResponse = createPaymentForOwner();
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            customerRepository.findById(ownerAccount.getCustomerId()).orElseThrow().deactivate();
        });
        var initialCheckoutState = readCheckoutState(orderId);

        mockMvc.perform(patch(BASE_PATH + "/{paymentId}/cancel", orderId, paymentResponse.paymentAttemptId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isUnauthorized());

        assertThat(readCheckoutState(orderId)).isEqualTo(initialCheckoutState);
    }

    private UserAccountEntity persistAccount(UserRole userRole) {
        return transactionTemplate.execute(transactionStatus -> {
            String accountEmail = UUID.randomUUID() + "@example.com";
            var persistedCustomer = customerRepository.saveAndFlush(new CustomerEntity(accountEmail, "Test Customer"));
            customerIds.add(persistedCustomer.getId());
            var persistedAccount = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(persistedCustomer.getId()).email(accountEmail)
                    .passwordHash("unused-password-hash").emailVerified(true).role(userRole).build());
            accountIds.add(persistedAccount.getId());
            return persistedAccount;
        });
    }

    private String createBearerAuthorization(UserAccountEntity userAccount) {
        return "Bearer " + accessTokenService.generateLoginToken(userAccount).accessToken();
    }

    private void persistProduct() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            productSku = "SKU-" + UUID.randomUUID();
            var persistedProduct = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku(productSku).name("Test Product").description("Description")
                    .price(UNIT_PRICE).currency(Currency.MXN).quantity(10L).active(true).build());
            productId = persistedProduct.getId();
            productIds.add(productId);
        });
    }

    private UUID persistOrderWithItems(UUID customerId) {
        return transactionTemplate.execute(transactionStatus -> {
            var persistedOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(customerId).currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder().sku(productSku).description("Description")
                            .unitPrice(UNIT_PRICE).quantity(2L).build())
                    .build());
            orderIds.add(persistedOrder.getId());
            return persistedOrder.getId();
        });
    }

    private CreatePaymentAttemptRequest createPaymentAttemptRequest() {
        return new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
    }

    private PaymentCheckoutResponse createPaymentForOwner() {
        return paymentAttemptService.initializeCheckout(orderId, createPaymentAttemptRequest());
    }

    private CheckoutState readCheckoutState(UUID persistedOrderId) {
        return transactionTemplate.execute(transactionStatus -> {
            var persistedOrder = orderRepository.findById(persistedOrderId).orElseThrow();
            var orderItemStates = persistedOrder.getItems().stream()
                    .map(orderItem -> new OrderItemState(orderItem.getId(), orderItem.getQuantity(),
                            orderItem.getUnitPrice(), orderItem.getLineTotal()))
                    .toList();
            var paymentStates = paymentAttemptRepository.findByOrderId(persistedOrderId).stream()
                    .map(payment -> new PaymentState(payment.getId(), payment.getOrderId(), payment.getStatus(),
                            payment.getAmount(), payment.getIdempotencyKey(), payment.getProviderRef(),
                            payment.getFailureCode(), payment.getFailureMessage(), payment.getVersion(),
                            payment.getCreatedAt(), payment.getUpdatedAt()))
                    .toList();
            long productStock = productRepository.findById(productId).orElseThrow().getQuantity();
            return new CheckoutState(persistedOrder.getStatus(), persistedOrder.getVersion(),
                    persistedOrder.getAmountTotal(), orderItemStates, paymentStates, productStock);
        });
    }

    private record CheckoutState(OrderStatus orderStatus, Long orderVersion, BigDecimal amountTotal,
            List<OrderItemState> items, List<PaymentState> payments, long productStock) {
    }

    private record OrderItemState(UUID id, Long quantity, BigDecimal unitPrice, BigDecimal lineTotal) {
    }

    private record PaymentState(UUID id, UUID orderId, PaymentStatus status, BigDecimal amount,
            String idempotencyKey, String providerRef, Integer failureCode, String failureMessage,
            Long version, Instant createdAt, Instant updatedAt) {
    }
}
