package com.orders.messages.orders_demo.app.auth.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;

@AutoConfigureMockMvc
@SpringBootTest
class AuthLogoutIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;

    private static final String PASSWORD = "strong-test-password";
    private static final String LOGOUT_PATH = "/api/v1/auth/logout";
    private static final String LOGOUT_ALL_PATH = "/api/v1/auth/logout-all";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AuthService authService;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private AccessTokenRepository accessTokenRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
        });
    }

    /*
     * Current session
     */

    @Test
    void shouldLogOutWith204AndRejectFurtherRequestsUsingRevokedToken() throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        performLogout(loginResponse.accessToken())
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        assertTokenWasDeleted(loginResponse.accessToken());
        assertAccountAndCustomerStillExist(registeredAccount, loginResponse.customerId());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldKeepAnotherSessionOfSameAccountAuthenticated() throws Exception {
        var registeredAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(registeredAccount.email());
        var otherLoginResponse = loginThroughHttp(registeredAccount.email());

        performLogout(currentLoginResponse.accessToken())
                .andExpect(status().isNoContent());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenStillExists(otherLoginResponse.accessToken());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherLoginResponse.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void shouldKeepAnotherAccountsSessionAuthenticated() throws Exception {
        var currentAccount = registerAccount();
        var otherAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(currentAccount.email());
        var otherLoginResponse = loginThroughHttp(otherAccount.email());

        performLogout(currentLoginResponse.accessToken())
                .andExpect(status().isNoContent());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenStillExists(otherLoginResponse.accessToken());
        assertAccountAndCustomerStillExist(otherAccount, otherLoginResponse.customerId());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherLoginResponse.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectRepeatedLogoutWithRevokedTokenWithoutRevokingOtherSession() throws Exception {
        var registeredAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(registeredAccount.email());
        var otherLoginResponse = loginThroughHttp(registeredAccount.email());
        performLogout(currentLoginResponse.accessToken())
                .andExpect(status().isNoContent());

        performLogout(currentLoginResponse.accessToken())
                .andExpect(status().isUnauthorized());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenStillExists(otherLoginResponse.accessToken());
    }

    @Test
    void shouldRevokeHeaderTokenInsteadOfAnotherTokenSuppliedInBody() throws Exception {
        var registeredAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(registeredAccount.email());
        var otherLoginResponse = loginThroughHttp(registeredAccount.email());
        String logoutJson = "{\"accessToken\":\"" + otherLoginResponse.accessToken() + "\"}";

        mockMvc.perform(post(LOGOUT_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + currentLoginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(logoutJson))
                .andExpect(status().isNoContent());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenStillExists(otherLoginResponse.accessToken());
    }

    /*
     * Rejected logout requests
     */

    @Test
    void shouldRejectLogoutWithoutTokenAndKeepExistingSession() throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        mockMvc.perform(post(LOGOUT_PATH))
                .andExpect(status().isUnauthorized());

        assertTokenStillExists(loginResponse.accessToken());
    }

    @ParameterizedTest
    @ValueSource(strings = { "Bearer unknown-token", "Bearer ", "Bearer", "Basic credentials" })
    void shouldRejectInvalidAuthorizationWithoutRevokingExistingSession(String authorizationHeader) throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        mockMvc.perform(post(LOGOUT_PATH)
                .header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());

        assertTokenStillExists(loginResponse.accessToken());
    }

    @Test
    void shouldRejectExpiredTokenWithoutDeletingAnotherSession() throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());
        String expiredRawToken = persistExpiredToken(registeredAccount.id());

        performLogout(expiredRawToken)
                .andExpect(status().isUnauthorized());

        assertTokenStillExists(expiredRawToken);
        assertTokenStillExists(loginResponse.accessToken());
    }

    /*
     * All sessions
     */

    @Test
    void shouldLogOutAllSessionsWith204AndRejectBothTokens() throws Exception {
        var registeredAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(registeredAccount.email());
        var otherLoginResponse = loginThroughHttp(registeredAccount.email());

        performLogoutAll(currentLoginResponse.accessToken())
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenWasDeleted(otherLoginResponse.accessToken());
        assertAccountAndCustomerStillExist(registeredAccount, currentLoginResponse.customerId());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + currentLoginResponse.accessToken()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherLoginResponse.accessToken()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldKeepAnotherAccountsSessionAuthenticatedAfterLogoutAll() throws Exception {
        var currentAccount = registerAccount();
        var otherAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(currentAccount.email());
        var otherLoginResponse = loginThroughHttp(otherAccount.email());

        performLogoutAll(currentLoginResponse.accessToken())
                .andExpect(status().isNoContent());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenStillExists(otherLoginResponse.accessToken());
        assertAccountAndCustomerStillExist(otherAccount, otherLoginResponse.customerId());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherLoginResponse.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void shouldUseAuthenticatedAccountInsteadOfAccountIdSuppliedInBody() throws Exception {
        var currentAccount = registerAccount();
        var otherAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(currentAccount.email());
        var secondCurrentLoginResponse = loginThroughHttp(currentAccount.email());
        var otherLoginResponse = loginThroughHttp(otherAccount.email());
        String logoutAllJson = "{\"accountId\":\"" + otherAccount.id() + "\"}";

        mockMvc.perform(post(LOGOUT_ALL_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + currentLoginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(logoutAllJson))
                .andExpect(status().isNoContent());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenWasDeleted(secondCurrentLoginResponse.accessToken());
        assertTokenStillExists(otherLoginResponse.accessToken());
    }

    @Test
    void shouldRejectLogoutAllWithoutTokenAndKeepExistingSession() throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        mockMvc.perform(post(LOGOUT_ALL_PATH))
                .andExpect(status().isUnauthorized());

        assertTokenStillExists(loginResponse.accessToken());
    }

    @ParameterizedTest
    @ValueSource(strings = { "Bearer unknown-token", "Bearer ", "Basic credentials" })
    void shouldRejectLogoutAllWithInvalidAuthorizationWithoutRevokingSessions(String authorizationHeader)
            throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());

        mockMvc.perform(post(LOGOUT_ALL_PATH)
                .header(HttpHeaders.AUTHORIZATION, authorizationHeader))
                .andExpect(status().isUnauthorized());

        assertTokenStillExists(loginResponse.accessToken());
    }

    @Test
    void shouldRejectLogoutAllWithExpiredTokenWithoutRevokingActiveSession() throws Exception {
        var registeredAccount = registerAccount();
        var loginResponse = loginThroughHttp(registeredAccount.email());
        String expiredRawToken = persistExpiredToken(registeredAccount.id());

        performLogoutAll(expiredRawToken)
                .andExpect(status().isUnauthorized());

        assertTokenStillExists(expiredRawToken);
        assertTokenStillExists(loginResponse.accessToken());
    }

    @Test
    void shouldRejectRepeatedLogoutAllWithRevokedToken() throws Exception {
        var registeredAccount = registerAccount();
        var currentLoginResponse = loginThroughHttp(registeredAccount.email());
        performLogoutAll(currentLoginResponse.accessToken())
                .andExpect(status().isNoContent());

        performLogoutAll(currentLoginResponse.accessToken())
                .andExpect(status().isUnauthorized());

        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertAccountAndCustomerStillExist(registeredAccount, currentLoginResponse.customerId());
    }

    @Test
    void shouldAllowNewLoginAfterLogoutAllWithoutReactivatingOldToken() throws Exception {
        var registeredAccount = registerAccount();
        var oldLoginResponse = loginThroughHttp(registeredAccount.email());
        performLogoutAll(oldLoginResponse.accessToken())
                .andExpect(status().isNoContent());

        var newLoginResponse = loginThroughHttp(registeredAccount.email());

        assertThat(newLoginResponse.accessToken()).isNotEqualTo(oldLoginResponse.accessToken());
        assertTokenWasDeleted(oldLoginResponse.accessToken());
        assertTokenStillExists(newLoginResponse.accessToken());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + newLoginResponse.accessToken()))
                .andExpect(status().isOk());
    }

    private ResultActions performLogoutAll(String rawToken) throws Exception {
        return mockMvc.perform(post(LOGOUT_ALL_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + rawToken));
    }

    private UserAccountResponse registerAccount() {
        String accountEmail = UUID.randomUUID() + "@example.com";
        var registerRequest = new RegisterRequest(accountEmail, PASSWORD, "Test Customer");
        var registeredAccount = authService.register(registerRequest);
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
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readValue(loginResult.getResponse().getContentAsString(), LoginResponse.class);
    }

    private ResultActions performLogout(String rawToken) throws Exception {
        return mockMvc.perform(post(LOGOUT_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + rawToken));
    }

    private void assertTokenWasDeleted(String rawToken) throws Exception {
        String tokenHash = calculateSha256Hash(rawToken);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findByTokenHash(tokenHash)).isEmpty();
        });
    }

    private void assertTokenStillExists(String rawToken) throws Exception {
        String tokenHash = calculateSha256Hash(rawToken);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findByTokenHash(tokenHash)).isPresent();
        });
    }

    private void assertAccountAndCustomerStillExist(UserAccountResponse registeredAccount, UUID customerId) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
            var persistedCustomer = customerRepository.findById(customerId).orElseThrow();
            assertThat(persistedAccount.getCustomerId()).isEqualTo(customerId);
            assertThat(persistedAccount.getEmail()).isEqualTo(registeredAccount.email());
            assertThat(persistedCustomer.getStatus()).isEqualTo(CustomerStatus.ACTIVE);
        });
    }

    private String persistExpiredToken(UUID accountId) throws Exception {
        String expiredRawToken = "expired-" + UUID.randomUUID();
        String tokenHash = calculateSha256Hash(expiredRawToken);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(accountId).orElseThrow();
            accessTokenRepository.saveAndFlush(AccessTokenEntity.builder()
                    .account(persistedAccount).tokenHash(tokenHash)
                    .expiresAt(Instant.now().minusSeconds(60)).build());
        });
        return expiredRawToken;
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256")
                .digest(rawToken.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(tokenHashBytes);
    }
}
