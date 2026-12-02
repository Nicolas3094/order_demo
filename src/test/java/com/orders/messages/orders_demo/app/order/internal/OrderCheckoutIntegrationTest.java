package com.orders.messages.orders_demo.app.order.internal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

import com.orders.messages.orders_demo.app.security.AdminHttpTestConfiguration;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.api.CreateOrderItemRequest;
import com.orders.messages.orders_demo.app.order.api.CreateOrderRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentSucceededRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentFailedRequest;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.orders.messages.orders_demo.app.product.api.CreateProductRequest;
import com.orders.messages.orders_demo.app.product.api.ProductResponse;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

@AutoConfigureMockMvc
@Import(AdminHttpTestConfiguration.class)
class OrderCheckoutIntegrationTest extends PostgresContainer {

    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private OrderItemRepository orderItemRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;

    @MockitoBean
    private StripeCheckoutService stripeCheckoutService;

    private String ownerAuthorization;
    private String email;
    private UserAccountEntity ownerAccount;

    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> orderItemsIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> productIds = new ArrayList<>();
    private final List<UUID> paymentsIds = new ArrayList<>();
    private final List<UUID> accountsId = new ArrayList<>();

    private static final String PRODUCT_BASE_PATH = "/api/v1/products";
    private static final String ORDER_BASE_PATH = "/api/v1/orders";
    private static final String AUTH_BASE_PATH = "/api/v1/auth";
    private static final String PASSWORD = "strong_password";
    private static final String NAME = "user name";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/local";
    private static final String SESSION_ID = "cs_test_checkout";
    private static final String SECOND_SESSION_ID = "cs_second_test_checkout";
    private static final String SKU = "prduct_sku";

    private UUID productId;

    @AfterEach
    private void cleanUp() {
        transactionTemplate.executeWithoutResult(status -> {
            orderItemsIds.forEach(orderItemRepository::deleteById);
            orderItemRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            productIds.forEach(productRepository::deleteById);
            productRepository.flush();
            paymentsIds.forEach(paymentAttemptRepository::deleteById);
            paymentAttemptRepository.flush();
            accountsId.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
        });
        orderItemsIds.clear();
        orderIds.clear();
        customerIds.clear();
        productIds.clear();
        paymentsIds.clear();
        accountsId.clear();
    }

    @BeforeEach
    void setUp() throws Exception {
        email = UUID.randomUUID() + "@email.com";
        var request = new RegisterRequest(email, PASSWORD, NAME);
        var responseAccount = register(request);
        ownerAccount = userAccountRepository.findById(responseAccount.id()).orElseThrow();
        customerIds.add(ownerAccount.getCustomerId());
        // This checkout fixture starts verified; email confirmation has dedicated HTTP tests.
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            userAccountRepository.findById(ownerAccount.getId()).orElseThrow().verifyEmail();
        });
    }

    @BeforeEach
    void httpSetup() throws Exception {
        var login = login(new LoginRequest(email, PASSWORD));
        ownerAuthorization = "Bearer " + login.accessToken();
        productId = postProduct(SKU, "123.00", 5L);
    }

    @Test
    void shouldCompleteCheckoutThroughHttpWithSucceededPaymentPaidOrderAndCorrectTotalAndStock() throws Exception {
        final String idempotencyKey = "IDEMPOTENCY-KEY";

        UUID orderId = postOrder(ownerAccount.getCustomerId());
        addOrderItem(orderId, SKU, 2L);
        UUID paymentId = postPaymentAttempt(orderId, idempotencyKey);
        markPaymentAsSucceeded(orderId, paymentId, idempotencyKey);

        transactionTemplate.executeWithoutResult(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            var persistedProduct = productRepository.findById(productId).orElseThrow();
            var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();

            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedProduct.getQuantity()).isEqualTo(3L);
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(persistedPayment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(persistedPayment.getIdempotencyKey()).isEqualTo(idempotencyKey);
            assertThat(persistedPayment.getOrderId()).isEqualTo(orderId);
        });
    }

    @Test
    void shouldRejectAddingItemWithInsufficientStockThroughHttpWithoutChangingItemsOrderTotalOrStock()
            throws Exception {
        var request = new CreateOrderItemRequest(SKU, 4L);

        UUID orderId = postOrder(ownerAccount.getCustomerId());
        OrderItemResponse existingItem = addOrderItem(orderId, SKU, 2L);
        mockMvc.perform(
                post("/api/v1/orders/{orderId}/items", orderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Product with SKU " + SKU + " has not enough stock."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + orderId + "/items"));

        transactionTemplate.executeWithoutResult(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            var persistedProduct = productRepository.findById(productId).orElseThrow();

            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            var persistedItem = persistedOrder.getItems().get(0);
            assertThat(persistedItem.getId()).isEqualTo(existingItem.id());
            assertThat(persistedItem.getSku()).isEqualTo(SKU);
            assertThat(persistedItem.getQuantity()).isEqualTo(2L);
            assertThat(persistedItem.getUnitPrice()).isEqualByComparingTo("123.00");
            assertThat(persistedItem.getLineTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedProduct.getQuantity()).isEqualTo(5L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).isEmpty();
        });
    }

    @Test
    void shouldRecordFailedPaymentThroughHttpAndReleaseStockWithUnchangedOrderTotal() throws Exception {
        final String idempotencyKey = UUID.randomUUID().toString();

        UUID orderId = postOrder(ownerAccount.getCustomerId());
        OrderItemResponse existingItem = addOrderItem(orderId, SKU, 2L);
        UUID paymentId = postPaymentAttempt(orderId, idempotencyKey);
        var request = new PaymentFailedRequest(402, "Payment declined.");

        mockMvc.perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/failed", orderId, paymentId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value(402))
                .andExpect(jsonPath("$.failureMessage").value("Payment declined."));

        transactionTemplate.executeWithoutResult(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            var persistedProduct = productRepository.findById(productId).orElseThrow();
            var persistedPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();

            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            var persistedItem = persistedOrder.getItems().get(0);
            assertThat(persistedItem.getId()).isEqualTo(existingItem.id());
            assertThat(persistedItem.getQuantity()).isEqualTo(2L);
            assertThat(persistedItem.getLineTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedProduct.getQuantity()).isEqualTo(5L);
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(persistedPayment.getFailureCode()).isEqualTo(402);
            assertThat(persistedPayment.getFailureMessage()).isEqualTo("Payment declined.");
            assertThat(persistedPayment.getAmount()).isEqualByComparingTo("246.00");
            assertThat(persistedPayment.getOrderId()).isEqualTo(orderId);
            assertThat(persistedPayment.getIdempotencyKey()).isEqualTo(idempotencyKey);
            assertThat(persistedPayment.getProviderRef()).isNull();
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        });
    }

    @Test
    void shouldRejectPaymentForCancelledOrderThroughHttpWithoutCreatingPaymentOrChangingRestoredStock()
            throws Exception {
        var request = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
        UUID orderId = postOrder(ownerAccount.getCustomerId());
        OrderItemResponse existingItem = addOrderItem(orderId, SKU, 2L);

        mockMvc.perform(
                patch("/api/v1/orders/{orderId}/cancel", orderId)
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        transactionTemplate.executeWithoutResult(status -> {
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(5L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).isEmpty();
        });
        mockMvc.perform(
                post("/api/v1/orders/{orderId}/payments", orderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Only pending orders can be modified."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + orderId + "/payments"));

        transactionTemplate.executeWithoutResult(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();

            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            var persistedItem = persistedOrder.getItems().get(0);
            assertThat(persistedItem.getId()).isEqualTo(existingItem.id());
            assertThat(persistedItem.getQuantity()).isEqualTo(2L);
            assertThat(persistedItem.getLineTotal()).isEqualByComparingTo("246.00");
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(5L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).isEmpty();
            assertThat(paymentAttemptRepository.findByIdempotencyKey(request.idempotencyKey())).isEmpty();
        });
    }

    @Test
    void shouldRejectIdempotencyKeyFromAnotherOrderThroughHttpWith409WithoutCreatingOrChangingPayments()
            throws Exception {
        final String idempotencyKey = UUID.randomUUID().toString();
        var request = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, idempotencyKey);

        UUID firstOrderId = postOrder(ownerAccount.getCustomerId());
        addOrderItem(firstOrderId, SKU, 1L);
        UUID firstPaymentId = postPaymentAttempt(firstOrderId, idempotencyKey);
        markPaymentAsSucceeded(firstOrderId, firstPaymentId, idempotencyKey);
        UUID secondOrderId = postOrder(ownerAccount.getCustomerId());
        addOrderItem(secondOrderId, SKU, 2L);
        UUID secondPaymentId = postSecondPaymentAttempt(secondOrderId, UUID.randomUUID().toString());
        var originalPayments = transactionTemplate.execute(status -> paymentAttemptRepository.findAll().stream()
                .map(payment -> List.of(payment.getId(), objectMapper.valueToTree(payment)))
                .toList());
        mockMvc.perform(
                post("/api/v1/orders/{orderId}/payments", secondOrderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Requested order ID is not equal to payment's order."))
                .andExpect(jsonPath("$.path").value("/api/v1/orders/" + secondOrderId + "/payments"));

        transactionTemplate.executeWithoutResult(status -> {
            var persistedPayments = paymentAttemptRepository.findAll().stream()
                    .map(payment -> List.of(payment.getId(), objectMapper.valueToTree(payment)))
                    .toList();

            assertThat(persistedPayments).containsExactlyInAnyOrderElementsOf(originalPayments);
            assertThat(paymentAttemptRepository.findByIdempotencyKey(idempotencyKey).orElseThrow().getId())
                    .isEqualTo(firstPaymentId);
            assertThat(paymentAttemptRepository.findByOrderId(firstOrderId))
                    .extracting(payment -> payment.getId()).containsExactly(firstPaymentId);
            assertThat(paymentAttemptRepository.findByOrderId(secondOrderId))
                    .extracting(payment -> payment.getId()).containsExactly(secondPaymentId);
            assertThat(orderRepository.findById(firstOrderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PAID);
            assertThat(orderRepository.findById(secondOrderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(2L);
        });
    }

    @Test
    void shouldRejectItemChangesAfterSuccessfulPaymentThroughHttpWithoutChangingItemsTotalStockOrPayment()
            throws Exception {
        final String idempotencyKey = UUID.randomUUID().toString();

        UUID orderId = postOrder(ownerAccount.getCustomerId());
        OrderItemResponse item = addOrderItem(orderId, SKU, 2L);
        UUID paymentId = postPaymentAttempt(orderId, idempotencyKey);
        markPaymentAsSucceeded(orderId, paymentId, idempotencyKey);
        var originalPayment = transactionTemplate.execute(status -> objectMapper.valueToTree(
                paymentAttemptRepository.findById(paymentId).orElseThrow()));

        var requests = List.of(
                post("/api/v1/orders/{orderId}/items", orderId)
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CreateOrderItemRequest(SKU, 1L))),
                patch("/api/v1/orders/{orderId}/items/{itemId}/quantity", orderId, item.id())
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quanity\":3}"),
                patch("/api/v1/orders/{orderId}/items/{itemId}/price", orderId, item.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"unitPrice\":200.00}"),
                delete("/api/v1/orders/{orderId}/items/{itemId}", orderId, item.id())
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization));

        for (var request : requests) {
            mockMvc.perform(request)
                    .andExpect(status().isConflict())
                    .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.status").value(409))
                    .andExpect(jsonPath("$.message").value("Only pending orders can be modified."));

            transactionTemplate.executeWithoutResult(status -> {
                var persistedOrder = orderRepository.findById(orderId).orElseThrow();

                assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PAID);
                assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("246.00");
                assertThat(persistedOrder.getItems()).hasSize(1);
                var persistedItem = persistedOrder.getItems().get(0);
                assertThat(persistedItem.getId()).isEqualTo(item.id());
                assertThat(persistedItem.getSku()).isEqualTo(SKU);
                assertThat(persistedItem.getQuantity()).isEqualTo(2L);
                assertThat(persistedItem.getUnitPrice()).isEqualByComparingTo("123.00");
                assertThat(persistedItem.getLineTotal()).isEqualByComparingTo("246.00");
                assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(3L);
                assertThat(objectMapper.<com.fasterxml.jackson.databind.JsonNode>valueToTree(
                        paymentAttemptRepository.findById(paymentId).orElseThrow()))
                        .isEqualTo(originalPayment);
                assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
            });
        }
    }

    private OrderItemResponse addOrderItem(UUID orderId, String sku, Long quantity) throws Exception {
        var request = new CreateOrderItemRequest(sku, quantity);

        var resultMvc = mockMvc.perform(
                post("/api/v1/orders/{orderId}/items", orderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isCreated())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.sku").value(sku))
                .andExpect(jsonPath("$.quantity").value(quantity))
                .andReturn();

        OrderItemResponse response = objectMapper.readValue(resultMvc.getResponse().getContentAsString(),
                OrderItemResponse.class);

        orderItemsIds.add(response.id());

        return response;
    }

    private PaymentAttemptResponse markPaymentAsSucceeded(UUID orderId, UUID paymentId, String idempotencyKey)
            throws Exception {
        PaymentSucceededRequest paymentSucceededRequest = new PaymentSucceededRequest(SESSION_ID);

        var resultMvc = mockMvc
                .perform(patch("/api/v1/orders/{orderId}/payments/{paymentId}/succeeded", orderId, paymentId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(paymentSucceededRequest)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(paymentId.toString()))
                .andExpect(jsonPath("$.provider").value("STRIPE"))
                .andExpect(jsonPath("$.idempotencyKey").value(idempotencyKey))
                .andExpect(jsonPath("$.status").value("SUCCEEDED")).andReturn();

        PaymentAttemptResponse response = objectMapper.readValue(resultMvc.getResponse().getContentAsString(),
                PaymentAttemptResponse.class);

        return response;
    }

    private UUID postPaymentAttempt(UUID orderId, String idempotencyKey)
            throws Exception {
        CreatePaymentAttemptRequest paymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                idempotencyKey);

        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse(SESSION_ID, CHECKOUT_URL));

        var resultMvc = mockMvc.perform(
                post("/api/v1/orders/{orderId}/payments", orderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(paymentRequest))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.paymentAttemptId").isNotEmpty())
                .andExpect(jsonPath("$.provider").value("STRIPE"))
                .andExpect(jsonPath("$.providerCheckoutId").value(SESSION_ID))
                .andExpect(jsonPath("$.checkoutUrl").value(CHECKOUT_URL))
                .andReturn();

        var response = objectMapper.readValue(resultMvc.getResponse().getContentAsString(),
                PaymentCheckoutResponse.class);

        paymentsIds.add(response.paymentAttemptId());

        return response.paymentAttemptId();
    }

    private UUID postSecondPaymentAttempt(UUID orderId, String idempotencyKey)
            throws Exception {
        CreatePaymentAttemptRequest paymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                idempotencyKey);

        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse(SECOND_SESSION_ID, CHECKOUT_URL));

        var resultMvc = mockMvc.perform(
                post("/api/v1/orders/{orderId}/payments", orderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(paymentRequest))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.paymentAttemptId").isNotEmpty())
                .andExpect(jsonPath("$.provider").value("STRIPE"))
                .andExpect(jsonPath("$.providerCheckoutId").value(SECOND_SESSION_ID))
                .andExpect(jsonPath("$.checkoutUrl").value(CHECKOUT_URL))
                .andReturn();

        var response = objectMapper.readValue(resultMvc.getResponse().getContentAsString(),
                PaymentCheckoutResponse.class);

        paymentsIds.add(response.paymentAttemptId());

        return response.paymentAttemptId();
    }

    private UUID postOrder(UUID customerId) throws Exception {
        MvcResult resultMvc = mockMvc.perform(
                post(ORDER_BASE_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createOrderRequest(customerId)))
                        .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(customerId.toString()))
                .andExpect(jsonPath("$.amountTotal").value(BigDecimal.ZERO))
                .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"))
                .andReturn();

        OrderResponse response = objectMapper.readValue(resultMvc.getResponse().getContentAsString(),
                OrderResponse.class);

        orderIds.add(response.id());

        return response.id();
    }

    private UUID postProduct(String sku, String unitPrice, Long stock) throws Exception {
        var productRequest = createProductRequest(sku, unitPrice, stock);

        var result = mockMvc.perform(
                post(PRODUCT_BASE_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(productRequest)))
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.sku").value(sku))
                .andReturn();

        var response = objectMapper.readValue(result.getResponse().getContentAsString(),
                ProductResponse.class);

        productIds.add(response.id());

        return response.id();
    }

    private UserAccountResponse register(RegisterRequest request) throws Exception {

        var result = mockMvc.perform(
                post(AUTH_BASE_PATH + "/register").with(fromTestClient())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.email").value(request.email()))
                .andExpect(jsonPath("$.role").value("CUSTOMER"));
        var response = objectMapper.readValue(result.andReturn().getResponse().getContentAsString(),
                UserAccountResponse.class);

        accountsId.add(response.id());

        return response;
    }

    private LoginResponse login(LoginRequest request) throws Exception {
        var result = mockMvc.perform(
                post(AUTH_BASE_PATH + "/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.email").value(request.email()))
                .andExpect(jsonPath("$.customerId").value(ownerAccount.getCustomerId().toString()))
                .andExpect(jsonPath("$.role").value(ownerAccount.getRole().toString()))
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty());

        var response = objectMapper.readValue(result.andReturn().getResponse().getContentAsString(),
                LoginResponse.class);

        return response;
    }

    private CreateProductRequest createProductRequest(String sku, String unitPrice, Long stock) {
        return new CreateProductRequest(
                sku,
                UUID.randomUUID().toString() + "Product",
                UUID.randomUUID().toString(),
                new BigDecimal(unitPrice),
                Currency.MXN, true,
                stock);
    }

    private static CreateOrderRequest createOrderRequest(UUID customerId) {
        return CreateOrderRequest.builder()
                .customerId(customerId)
                .currency(Currency.MXN)
                .build();
    }

}
