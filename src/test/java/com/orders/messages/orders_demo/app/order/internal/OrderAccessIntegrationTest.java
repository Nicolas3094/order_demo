package com.orders.messages.orders_demo.app.order.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.api.CreateOrderItemRequest;
import com.orders.messages.orders_demo.app.order.api.CreateOrderRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemChangeQuantityRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemChangeUnitPriceRequest;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

@AutoConfigureMockMvc
@SpringBootTest
class OrderAccessIntegrationTest extends PostgresContainer {

    private static final BigDecimal UNIT_PRICE = new BigDecimal("10.00");
    private static final String ACCESS_DENIED_MESSAGE = "You do not have permission to access this customer's resources.";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private AccessTokenService accessTokenService;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> productIds = new ArrayList<>();

    private UserAccountEntity ownerAccount;
    private UserAccountEntity otherAccount;
    private String ownerAuthorization;
    private String otherAuthorization;
    private String adminAuthorization;
    private UUID orderId;
    private UUID orderItemId;
    private UUID productId;
    private String productSku;

    @BeforeEach
    void setUp() {
        ownerAccount = persistAccount(UserRole.CUSTOMER);
        otherAccount = persistAccount(UserRole.CUSTOMER);
        var adminAccount = persistAccount(UserRole.ADMIN);
        ownerAuthorization = createBearerAuthorization(ownerAccount);
        otherAuthorization = createBearerAuthorization(otherAccount);
        adminAuthorization = createBearerAuthorization(adminAccount);
        persistOrderWithItem();
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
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
     * Customer orders
     */

    @Test
    void shouldListCustomerOrdersWhenRequestedByOwner() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders", ownerAccount.getCustomerId())
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldReadCustomerOrderWhenRequestedByOwner() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders/{orderId}", ownerAccount.getCustomerId(), orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectListingAnotherCustomersOrders() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders", ownerAccount.getCustomerId())
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ACCESS_DENIED_MESSAGE));
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectReadingAnotherCustomersOrderThroughCustomerPath() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders/{orderId}", ownerAccount.getCustomerId(), orderId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ACCESS_DENIED_MESSAGE));
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldListCustomerOrdersWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders", ownerAccount.getCustomerId())
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldReadCustomerOrderWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders/{orderId}", ownerAccount.getCustomerId(), orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectAnotherCustomersOrderIdUnderOwnCustomerPathWith404() throws Exception {
        mockMvc.perform(get("/api/v1/customers/{customerId}/orders/{orderId}",
                otherAccount.getCustomerId(), orderId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isNotFound());
        assertOrderAndStockUnchanged();
    }

    /*
     * Direct order access
     */

    @Test
    void shouldReadOrderWhenRequestedByOwner() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectReadingAnotherCustomersOrderThroughDirectPath() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}", orderId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldReadOrderWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}", orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectCreatingOrderForAnotherCustomerWithoutPersistingIt() throws Exception {
        var createOrderRequest = CreateOrderRequest.builder()
                .customerId(otherAccount.getCustomerId()).currency(Currency.MXN).build();

        mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ACCESS_DENIED_MESSAGE));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findAll()).extracting(OrderEntity::getId).containsExactly(orderId);
        });
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldReuseOwnOpenOrderThroughHttp() throws Exception {
        var createOrderRequest = CreateOrderRequest.builder()
                .customerId(ownerAccount.getCustomerId()).currency(Currency.MXN).build();

        mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()));
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectCancellingAnotherCustomersOrderWithoutChangingStateItemsOrStock() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/cancel", orderId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldCancelOrderWhenRequestedByOwner() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/cancel", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10);
        });
    }

    @Test
    void shouldCancelOrderWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/cancel", orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10);
        });
    }

    /*
     * Order items
     */

    @Test
    void shouldListItemsWhenRequestedByOwner() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectListingAnotherCustomersItems() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldListItemsWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldReadItemWhenRequestedByOwner() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}/items/{itemId}", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectReadingAnotherCustomersItem() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}/items/{itemId}", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldReadItemWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(get("/api/v1/orders/{orderId}/items/{itemId}", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldCreateItemWhenRequestedByOwner() throws Exception {
        mockMvc.perform(post("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new CreateOrderItemRequest(productSku, 1L))))
                .andExpect(status().isCreated());
        assertPersistedItemQuantity(3L);
    }

    @Test
    void shouldRejectCreatingItemInAnotherCustomersOrder() throws Exception {
        mockMvc.perform(post("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new CreateOrderItemRequest(productSku, 1L))))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldCreateItemWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(post("/api/v1/orders/{orderId}/items", orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new CreateOrderItemRequest(productSku, 1L))))
                .andExpect(status().isCreated());
        assertPersistedItemQuantity(3L);
    }

    @Test
    void shouldDeleteItemWhenRequestedByOwner() throws Exception {
        mockMvc.perform(delete("/api/v1/orders/{orderId}/items/{itemId}", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isNoContent());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            assertThat(persistedOrder.getItems()).isEmpty();
            assertThat(persistedOrder.getAmountTotal()).isZero();
        });
    }

    @Test
    void shouldRejectDeletingAnotherCustomersItem() throws Exception {
        mockMvc.perform(delete("/api/v1/orders/{orderId}/items/{itemId}", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldDeleteItemWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(delete("/api/v1/orders/{orderId}/items/{itemId}", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isNoContent());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            assertThat(persistedOrder.getItems()).isEmpty();
            assertThat(persistedOrder.getAmountTotal()).isZero();
        });
    }

    @Test
    void shouldChangeQuantityWhenRequestedByOwner() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/items/{itemId}/quantity", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new OrderItemChangeQuantityRequest(3L))))
                .andExpect(status().isOk());
        assertPersistedItemQuantity(3L);
    }

    @Test
    void shouldRejectChangingQuantityOfAnotherCustomersItem() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/items/{itemId}/quantity", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new OrderItemChangeQuantityRequest(3L))))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldChangeQuantityWhenRequestedByAdministrator() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/items/{itemId}/quantity", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new OrderItemChangeQuantityRequest(3L))))
                .andExpect(status().isOk());
        assertPersistedItemQuantity(3L);
    }

    @Test
    void shouldRejectOwnerChangingUnitPriceWithoutChangingItemOrTotal() throws Exception {
        var changeUnitPriceRequest = new OrderItemChangeUnitPriceRequest(new BigDecimal("5.00"));

        mockMvc.perform(patch("/api/v1/orders/{orderId}/items/{itemId}/price", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changeUnitPriceRequest)))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldAllowAdministratorChangingUnitPrice() throws Exception {
        var changeUnitPriceRequest = new OrderItemChangeUnitPriceRequest(new BigDecimal("5.00"));

        mockMvc.perform(patch("/api/v1/orders/{orderId}/items/{itemId}/price", orderId, orderItemId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changeUnitPriceRequest)))
                .andExpect(status().isOk());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            assertThat(persistedOrder.getItems().getFirst().getUnitPrice()).isEqualByComparingTo("5.00");
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("10.00");
        });
    }

    @Test
    void shouldRejectReadingAnotherOrdersItemUnderOwnedOrderPath() throws Exception {
        UUID anotherOrderItemId = persistAnotherOrderWithItem();

        mockMvc.perform(get("/api/v1/orders/{orderId}/items/{itemId}", orderId, anotherOrderItemId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isNotFound());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldRejectChangingAnotherOrdersItemUnderOwnedOrderPath() throws Exception {
        UUID anotherOrderItemId = persistAnotherOrderWithItem();
        var changeQuantityRequest = new OrderItemChangeQuantityRequest(3L);

        mockMvc.perform(patch("/api/v1/orders/{orderId}/items/{itemId}/quantity", orderId, anotherOrderItemId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changeQuantityRequest)))
                .andExpect(status().isNotFound());
        assertOrderAndStockUnchanged();
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var anotherOrder = orderRepository.findById(orderIds.getLast()).orElseThrow();
            assertThat(anotherOrder.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(anotherOrder.getAmountTotal()).isEqualByComparingTo("20.00");
        });
    }

    /*
     * Administrator operations
     */

    @Test
    void shouldRejectCustomerListingAllOrders() throws Exception {
        mockMvc.perform(get("/api/v1/orders").header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldAllowAdministratorListingAllOrders() throws Exception {
        mockMvc.perform(get("/api/v1/orders").header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(orderId.toString()));
    }

    @Test
    void shouldRejectCustomerExpiringOwnOrderWithoutChangingIt() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/expire", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isForbidden());
        assertOrderAndStockUnchanged();
    }

    @Test
    void shouldAllowAdministratorExpiringOrder() throws Exception {
        mockMvc.perform(patch("/api/v1/orders/{orderId}/expire", orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.EXPIRED);
        });
    }

    @Test
    void shouldRejectCustomerRefundingOwnPaidOrderWithoutChangingIt() throws Exception {
        markOrderAsPaid();

        mockMvc.perform(patch("/api/v1/orders/{orderId}/refund", orderId)
                .header(HttpHeaders.AUTHORIZATION, ownerAuthorization))
                .andExpect(status().isForbidden());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
        });
    }

    @Test
    void shouldAllowAdministratorRefundingPaidOrder() throws Exception {
        markOrderAsPaid();

        mockMvc.perform(patch("/api/v1/orders/{orderId}/refund", orderId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.REFUNDED);
        });
    }

    @Test
    void shouldAllowAdministratorCreatingOrderForAnotherCustomer() throws Exception {
        var createOrderRequest = CreateOrderRequest.builder()
                .customerId(otherAccount.getCustomerId()).currency(Currency.MXN).build();

        var creationResult = mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(otherAccount.getCustomerId().toString()))
                .andReturn();
        var createdOrder = objectMapper.readValue(
                creationResult.getResponse().getContentAsString(), OrderResponse.class);
        orderIds.add(createdOrder.id());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(orderRepository.findById(createdOrder.id()).orElseThrow().getCustomerId())
                    .isEqualTo(otherAccount.getCustomerId());
        });
    }

    @Test
    void shouldAllowCustomerCreatingOwnOrderWhenNoOpenOrderExists() throws Exception {
        var createOrderRequest = CreateOrderRequest.builder()
                .customerId(otherAccount.getCustomerId()).currency(Currency.MXN).build();

        var creationResult = mockMvc.perform(post("/api/v1/orders")
                .header(HttpHeaders.AUTHORIZATION, otherAuthorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createOrderRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.customerId").value(otherAccount.getCustomerId().toString()))
                .andReturn();
        var createdOrder = objectMapper.readValue(
                creationResult.getResponse().getContentAsString(), OrderResponse.class);
        orderIds.add(createdOrder.id());
    }

    private void markOrderAsPaid() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            persistedOrder.paymentInProgress();
            persistedOrder.markAsPaid();
        });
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

    private void persistOrderWithItem() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            productSku = "SKU-" + UUID.randomUUID();
            var persistedProduct = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku(productSku).name("Test Product").description("Description")
                    .price(UNIT_PRICE).currency(Currency.MXN).quantity(10L).active(true).build());
            productId = persistedProduct.getId();
            productIds.add(productId);
            var persistedOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(ownerAccount.getCustomerId()).currency(Currency.MXN)
                    .addItem(createOrderItem()).build());
            orderId = persistedOrder.getId();
            orderItemId = persistedOrder.getItems().getFirst().getId();
            orderIds.add(orderId);
        });
    }

    private UUID persistAnotherOrderWithItem() {
        return transactionTemplate.execute(transactionStatus -> {
            var persistedOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(otherAccount.getCustomerId()).currency(Currency.MXN)
                    .addItem(createOrderItem()).build());
            orderIds.add(persistedOrder.getId());
            return persistedOrder.getItems().getFirst().getId();
        });
    }

    private OrderItemEntity createOrderItem() {
        return OrderItemEntity.builder().sku(productSku).description("Description")
                .unitPrice(UNIT_PRICE).quantity(2L).build();
    }

    private void assertOrderAndStockUnchanged() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            assertThat(persistedOrder.getCustomerId()).isEqualTo(ownerAccount.getCustomerId());
            assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(persistedOrder.getVersion()).isZero();
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo("20.00");
            assertThat(persistedOrder.getItems()).hasSize(1);
            var persistedItem = persistedOrder.getItems().getFirst();
            assertThat(persistedItem.getId()).isEqualTo(orderItemId);
            assertThat(persistedItem.getQuantity()).isEqualTo(2L);
            assertThat(persistedItem.getUnitPrice()).isEqualByComparingTo(UNIT_PRICE);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
        });
    }

    private void assertPersistedItemQuantity(long expectedQuantity) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            assertThat(persistedOrder.getItems()).hasSize(1);
            assertThat(persistedOrder.getItems().getFirst().getQuantity()).isEqualTo(expectedQuantity);
            assertThat(persistedOrder.getAmountTotal()).isEqualByComparingTo(
                    UNIT_PRICE.multiply(BigDecimal.valueOf(expectedQuantity)));
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
        });
    }
}
