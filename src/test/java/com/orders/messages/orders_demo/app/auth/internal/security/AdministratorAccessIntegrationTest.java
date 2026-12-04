package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

@AutoConfigureMockMvc
@SpringBootTest
class AdministratorAccessIntegrationTest extends PostgresContainer {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private AccessTokenService accessTokenService;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> productIds = new ArrayList<>();
    private String customerAuthorization;
    private String adminAuthorization;
    private UUID targetCustomerId;
    private UUID productId;

    @BeforeEach
    void setUp() {
        var customerAccount = persistAccount(UserRole.CUSTOMER);
        var adminAccount = persistAccount(UserRole.ADMIN);
        customerAuthorization = "Bearer " + accessTokenService.generateLoginToken(customerAccount).accessToken();
        adminAuthorization = "Bearer " + accessTokenService.generateLoginToken(adminAccount).accessToken();
        targetCustomerId = customerAccount.getCustomerId();
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedProduct = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku("SKU-" + UUID.randomUUID()).name("Test Product").description("Description")
                    .price(new BigDecimal("10.00")).currency(Currency.MXN).quantity(10L).active(true).build());
            productId = persistedProduct.getId();
            productIds.add(productId);
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            productIds.forEach(productRepository::deleteById);
            productRepository.flush();
        });
    }

    /*
     * Product permissions
     */

    @Test
    void shouldAllowCustomerReadingProduct() throws Exception {
        mockMvc.perform(get("/api/v1/products/{productId}", productId)
                .header(HttpHeaders.AUTHORIZATION, customerAuthorization))
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectCustomerCreatingProductWithoutPersistingIt() throws Exception {
        String newProductSku = "NEW-" + UUID.randomUUID();
        String createProductJson = """
                {"sku":"%s","name":"New Product","description":"Description",
                 "price":10,"currency":"MXN","active":true,"quantity":10}
                """.formatted(newProductSku);

        mockMvc.perform(post("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, customerAuthorization)
                .contentType(MediaType.APPLICATION_JSON).content(createProductJson))
                .andExpect(status().isForbidden());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(productRepository.findBySku(newProductSku)).isEmpty();
        });
    }

    @Test
    void shouldAllowAdministratorCreatingProduct() throws Exception {
        String newProductSku = "NEW-" + UUID.randomUUID();
        String createProductJson = """
                {"sku":"%s","name":"New Product","description":"Description",
                 "price":10,"currency":"MXN","active":true,"quantity":10}
                """.formatted(newProductSku);

        mockMvc.perform(post("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON).content(createProductJson))
                .andExpect(status().isCreated());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedProduct = productRepository.findBySku(newProductSku).orElseThrow();
            productIds.add(persistedProduct.getId());
            assertThat(persistedProduct.getPrice()).isEqualByComparingTo("10.00");
        });
    }

    @ParameterizedTest(name = "Customer cannot modify product: {0}")
    @MethodSource("productChanges")
    void shouldRejectCustomerModifyingProductWithoutChangingIt(String operation, String changeProductJson)
            throws Exception {
        mockMvc.perform(patch("/api/v1/products/{productId}/{operation}", productId, operation)
                .header(HttpHeaders.AUTHORIZATION, customerAuthorization)
                .contentType(MediaType.APPLICATION_JSON).content(changeProductJson))
                .andExpect(status().isForbidden());
        assertProductUnchanged();
    }

    @ParameterizedTest(name = "Administrator can modify product: {0}")
    @MethodSource("productChanges")
    void shouldAllowAdministratorModifyingProduct(String operation, String changeProductJson) throws Exception {
        mockMvc.perform(patch("/api/v1/products/{productId}/{operation}", productId, operation)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization)
                .contentType(MediaType.APPLICATION_JSON).content(changeProductJson))
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectCustomerDeletingProductWithoutDeletingIt() throws Exception {
        mockMvc.perform(delete("/api/v1/products/{productId}", productId)
                .header(HttpHeaders.AUTHORIZATION, customerAuthorization))
                .andExpect(status().isForbidden());
        assertProductUnchanged();
    }

    @Test
    void shouldAllowAdministratorDeletingProduct() throws Exception {
        mockMvc.perform(delete("/api/v1/products/{productId}", productId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isNoContent());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(productRepository.findById(productId)).isEmpty();
        });
        productIds.clear();
    }

    /*
     * Customer administration
     */

    @Test
    void shouldRejectCustomerListingAllCustomers() throws Exception {
        mockMvc.perform(get("/api/v1/customers").header(HttpHeaders.AUTHORIZATION, customerAuthorization))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldAllowAdministratorListingAllCustomers() throws Exception {
        mockMvc.perform(get("/api/v1/customers").header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectCustomerBlockingItselfWithoutChangingStatus() throws Exception {
        mockMvc.perform(patch("/api/v1/customers/{customerId}/block", targetCustomerId)
                .header(HttpHeaders.AUTHORIZATION, customerAuthorization))
                .andExpect(status().isForbidden());
        assertCustomerStatus(CustomerStatus.ACTIVE);
    }

    @Test
    void shouldRejectCustomerActivatingAnotherCustomerWithoutChangingStatus() throws Exception {
        UUID blockedCustomerId = persistBlockedCustomer();

        mockMvc.perform(patch("/api/v1/customers/{customerId}/activate", blockedCustomerId)
                .header(HttpHeaders.AUTHORIZATION, customerAuthorization))
                .andExpect(status().isForbidden());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(customerRepository.findById(blockedCustomerId).orElseThrow().getStatus())
                    .isEqualTo(CustomerStatus.BLOCKED);
        });
    }

    @Test
    void shouldAllowAdministratorBlockingCustomer() throws Exception {
        mockMvc.perform(patch("/api/v1/customers/{customerId}/block", targetCustomerId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        assertCustomerStatus(CustomerStatus.BLOCKED);
    }

    @Test
    void shouldAllowAdministratorActivatingCustomer() throws Exception {
        UUID blockedCustomerId = persistBlockedCustomer();

        mockMvc.perform(patch("/api/v1/customers/{customerId}/activate", blockedCustomerId)
                .header(HttpHeaders.AUTHORIZATION, adminAuthorization))
                .andExpect(status().isOk());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(customerRepository.findById(blockedCustomerId).orElseThrow().getStatus())
                    .isEqualTo(CustomerStatus.ACTIVE);
        });
    }

    private static Stream<Arguments> productChanges() {
        return Stream.of(
                Arguments.of("price", "{\"price\":15}"),
                Arguments.of("increase-stock", "{\"quantity\":2}"),
                Arguments.of("decrease-stock", "{\"quantity\":2}"),
                Arguments.of("currency", "{\"currency\":\"USD\"}"),
                Arguments.of("name", "{\"name\":\"Changed Product\"}"),
                Arguments.of("description", "{\"description\":\"Changed description\"}"),
                Arguments.of("activate", "{}"),
                Arguments.of("deactivate", "{}"));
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

    private UUID persistBlockedCustomer() {
        return transactionTemplate.execute(transactionStatus -> {
            var persistedCustomer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Blocked Customer", CustomerStatus.BLOCKED));
            customerIds.add(persistedCustomer.getId());
            return persistedCustomer.getId();
        });
    }

    private void assertCustomerStatus(CustomerStatus expectedStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(customerRepository.findById(targetCustomerId).orElseThrow().getStatus())
                    .isEqualTo(expectedStatus);
        });
    }

    private void assertProductUnchanged() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedProduct = productRepository.findById(productId).orElseThrow();
            assertThat(persistedProduct.getPrice()).isEqualByComparingTo("10.00");
            assertThat(persistedProduct.getQuantity()).isEqualTo(10L);
            assertThat(persistedProduct.getCurrency()).isEqualTo(Currency.MXN);
            assertThat(persistedProduct.getName()).isEqualTo("Test Product");
            assertThat(persistedProduct.getDescription()).isEqualTo("Description");
            assertThat(persistedProduct.getActive()).isTrue();
        });
    }
}
