package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

@AutoConfigureMockMvc
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class SecurityConfigurationIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;

    private static final AtomicInteger NEXT_CLIENT_ADDRESS = new AtomicInteger();
    private final String clientAddress = "2001:db8::" + Integer.toHexString(NEXT_CLIENT_ADDRESS.incrementAndGet());

    private static final String PASSWORD = "UnaClaveSegura123!";
    private static final String PRODUCTS_PATH = "/api/v1/products";

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    @Autowired
    private TestRestTemplate httpClient;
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
    private AccessTokenRepository accessTokenRepository;

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
        });
        accountIds.clear();
        customerIds.clear();
    }

    /*
     * Public endpoints
     */

    @Test
    void shouldAllowRegistrationWithoutTokenOrCsrfToken() throws Exception {
        var registeredAccount = registerAccountThroughHttp();

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(userAccountRepository.findById(registeredAccount.id())).isPresent();
        });
    }

    @Test
    void shouldAllowLoginWithoutTokenOrCsrfToken() throws Exception {
        var registeredAccount = registerAccountThroughHttp();

        var loginResponse = loginThroughHttp(registeredAccount.email());

        UUID registeredCustomerId = transactionTemplate.execute(transactionStatus -> userAccountRepository
                .findById(registeredAccount.id()).orElseThrow().getCustomerId());
        assertThat(loginResponse.customerId()).isEqualTo(registeredCustomerId);
        assertThat(loginResponse.accessToken()).isNotBlank();
        assertThat(loginResponse.tokenType()).isEqualTo("Bearer");
    }

    /*
     * Protected endpoints
     */

    @Test
    void shouldRejectProtectedRequestWithoutTokenWith401() throws Exception {
        mockMvc.perform(get(PRODUCTS_PATH))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldRejectProtectedRequestWithUnsupportedAuthenticationSchemeWith401() throws Exception {
        mockMvc.perform(get(PRODUCTS_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Basic credentials"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldRejectProtectedRequestWithUnknownBearerTokenWith401() throws Exception {
        mockMvc.perform(get(PRODUCTS_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer unknown-access-token"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldRejectProtectedRequestWithExpiredTokenWithoutDeletingIt() throws Exception {
        var registeredAccount = registerAccountThroughHttp();
        String expiredRawToken = "expired-" + UUID.randomUUID();
        String expiredTokenHash = calculateSha256Hash(expiredRawToken);
        UUID expiredTokenId = persistExpiredToken(registeredAccount.id(), expiredTokenHash);

        mockMvc.perform(get(PRODUCTS_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredRawToken))
                .andExpect(status().isUnauthorized());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedToken = accessTokenRepository.findById(expiredTokenId).orElseThrow();
            assertThat(persistedToken.getTokenHash()).isEqualTo(expiredTokenHash);
            assertThat(persistedToken.getAccount().getId()).isEqualTo(registeredAccount.id());
        });
    }

    @Test
    void shouldAllowProtectedRequestWithTokenIssuedByLoginWithoutCreatingHttpSession() throws Exception {
        var registeredAccount = registerAccountThroughHttp();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        var protectedRequestResult = mockMvc.perform(get(PRODUCTS_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$").isArray())
                .andReturn();

        assertThat(protectedRequestResult.getRequest().getSession(false)).isNull();
        assertThat(protectedRequestResult.getResponse().getCookies()).isEmpty();
    }

    @Test
    void shouldNotReuseAuthenticationForNextRequestWithoutToken() throws Exception {
        var registeredAccount = registerAccountThroughHttp();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        mockMvc.perform(get(PRODUCTS_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isOk());

        mockMvc.perform(get(PRODUCTS_PATH))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn403OverHttpWhenUnverifiedCustomerListsAllOrders() throws Exception {
        var registeredAccount = registerAccountThroughHttp();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        var ordersResponse = performHttpRequest(HttpMethod.GET, "/api/v1/orders", loginResponse.accessToken());

        assertThat(ordersResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void shouldReturn403OverHttpWhenUnverifiedCustomerRequestsRefund() throws Exception {
        var registeredAccount = registerAccountThroughHttp();
        var loginResponse = loginThroughHttp(registeredAccount.email());
        String refundPath = "/api/v1/orders/" + UUID.randomUUID() + "/payments/" + UUID.randomUUID() + "/refunds";

        var refundResponse = performHttpRequest(HttpMethod.POST, refundPath, loginResponse.accessToken());

        assertThat(refundResponse.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void shouldReturn401OverHttpWhenListingOrdersWithoutToken() {
        var ordersResponse = httpClient.getForEntity("/api/v1/orders", String.class);

        assertThat(ordersResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void shouldReturn401OverHttpWhenRequestingRefundWithoutToken() {
        String refundPath = "/api/v1/orders/" + UUID.randomUUID() + "/payments/" + UUID.randomUUID() + "/refunds";

        var refundResponse = httpClient.postForEntity(refundPath, null, String.class);

        assertThat(refundResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void shouldReturn401OverHttpWhenRequestingRefundWithInvalidToken() {
        String refundPath = "/api/v1/orders/" + UUID.randomUUID() + "/payments/" + UUID.randomUUID() + "/refunds";

        var refundResponse = performHttpRequest(HttpMethod.POST, refundPath, "unknown-access-token");

        assertThat(refundResponse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void shouldAllowUnverifiedCustomerToReadProductsOverHttp() throws Exception {
        var registeredAccount = registerAccountThroughHttp();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        var productsResponse = performHttpRequest(HttpMethod.GET, PRODUCTS_PATH, loginResponse.accessToken());

        assertThat(productsResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> performHttpRequest(HttpMethod method, String path, String accessToken) {
        var httpHeaders = new HttpHeaders();
        httpHeaders.setBearerAuth(accessToken);
        var httpRequest = new HttpEntity<Void>(httpHeaders);
        return httpClient.exchange(path, method, httpRequest, String.class);
    }

    private UserAccountResponse registerAccountThroughHttp() throws Exception {
        String accountEmail = UUID.randomUUID() + "@example.com";
        var registerRequest = new RegisterRequest(accountEmail, PASSWORD, "Test Customer");

        var registrationResult = mockMvc.perform(post("/api/v1/auth/register")
                .with(request -> {
                    request.setRemoteAddr(clientAddress);
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.email").value(accountEmail))
                .andReturn();

        var registeredAccount = objectMapper.readValue(
                registrationResult.getResponse().getContentAsString(), UserAccountResponse.class);
        accountIds.add(registeredAccount.id());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
            customerIds.add(persistedAccount.getCustomerId());
        });
        return registeredAccount;
    }

    private LoginResponse loginThroughHttp(String accountEmail) throws Exception {
        var loginRequest = new LoginRequest(accountEmail, PASSWORD);
        var loginResult = mockMvc.perform(post("/api/v1/auth/login")
                .with(request -> {
                    request.setRemoteAddr(clientAddress);
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.customerId").isNotEmpty())
                .andExpect(jsonPath("$.accountId").doesNotExist())
                .andReturn();
        assertThat(loginResult.getRequest().getSession(false)).isNull();
        return objectMapper.readValue(loginResult.getResponse().getContentAsString(), LoginResponse.class);
    }

    private UUID persistExpiredToken(UUID accountId, String tokenHash) {
        return transactionTemplate.execute(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(accountId).orElseThrow();
            var expiredAccessToken = AccessTokenEntity.builder()
                    .account(persistedAccount)
                    .tokenHash(tokenHash)
                    .expiresAt(Instant.now().minusSeconds(60))
                    .build();
            return accessTokenRepository.saveAndFlush(expiredAccessToken).getId();
        });
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256")
                .digest(rawToken.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(tokenHashBytes);
    }
}
