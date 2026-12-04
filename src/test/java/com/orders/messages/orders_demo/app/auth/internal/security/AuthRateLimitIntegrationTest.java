package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.internal.AuthService;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

@AutoConfigureMockMvc
@SpringBootTest
class AuthRateLimitIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;

    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String PASSWORD = "correct-test-password";
    private static final String WRONG_PASSWORD = "incorrect-test-password";
    private static final String CLIENT_ADDRESS = "192.0.2.10";
    private static final String LOGIN_PATH = "/api/v1/auth/login";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @MockitoSpyBean
    private AuthService authService;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private AccessTokenRepository accessTokenRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @MockitoBean
    private Clock clock;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
        });
    }

    @Test
    void shouldRejectSixthAttemptWith429AndRetryAfterWithoutCreatingTokenOrChangingAccount() throws Exception {
        var account = registerAccount();
        reachFailureLimit(account.getEmail(), CLIENT_ADDRESS);

        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "900"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.message").value("Too many login attempts. Try again later."))
                .andExpect(jsonPath("$.path").value(LOGIN_PATH));

        assertThat(accessTokenRepository.findAll()).isEmpty();
        assertThat(userAccountRepository.findById(account.getId()).orElseThrow())
                .usingRecursiveComparison().isEqualTo(account);
    }

    @Test
    void shouldApplySameLimitToUnknownEmailWithoutCreatingAccountOrCustomer() throws Exception {
        String unknownEmail = UUID.randomUUID() + "@example.com";
        reachFailureLimit(unknownEmail, CLIENT_ADDRESS);

        performLogin(unknownEmail, PASSWORD, CLIENT_ADDRESS)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "900"))
                .andExpect(jsonPath("$.message").value("Too many login attempts. Try again later."));

        assertThat(userAccountRepository.existsByEmail(unknownEmail)).isFalse();
        assertThat(customerRepository.existsByEmail(unknownEmail)).isFalse();
        assertThat(accessTokenRepository.findAll()).isEmpty();
    }

    @Test
    void shouldAllowLoginAtWindowExpirationWithoutExtendingBlockOnRejectedRequests() throws Exception {
        var account = registerAccount();
        reachFailureLimit(account.getEmail(), CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "840"));
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(900));

        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.accessToken").isNotEmpty());
    }

    @Test
    void shouldClearFailuresAfterSuccessfulLoginAndKeepIssuedTokenValid() throws Exception {
        var account = registerAccount();
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        failLogin(account.getEmail(), CLIENT_ADDRESS);

        var loginResult = performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS)
                .andExpect(status().isOk()).andReturn();

        reachFailureLimit(account.getEmail(), CLIENT_ADDRESS);
        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isTooManyRequests());
        var loginResponse = objectMapper.readValue(loginResult.getResponse().getContentAsString(), LoginResponse.class);
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void shouldKeepDifferentClientAddressIndependent() throws Exception {
        var account = registerAccount();
        reachFailureLimit(account.getEmail(), CLIENT_ADDRESS);

        performLogin(account.getEmail(), PASSWORD, "192.0.2.20").andExpect(status().isOk());
        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isTooManyRequests());
    }

    @Test
    void shouldKeepDifferentEmailOnSameAddressIndependent() throws Exception {
        var blockedAccount = registerAccount();
        var otherAccount = registerAccount();
        reachFailureLimit(blockedAccount.getEmail(), CLIENT_ADDRESS);

        performLogin(otherAccount.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isOk());
        performLogin(blockedAccount.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isTooManyRequests());
    }

    @Test
    void shouldNotTrustForwardedAddressHeaderToBypassLimit() throws Exception {
        var account = registerAccount();
        reachFailureLimit(account.getEmail(), CLIENT_ADDRESS);
        var loginRequest = new LoginRequest(account.getEmail(), PASSWORD);

        mockMvc.perform(post(LOGIN_PATH).with(request -> {
            request.setRemoteAddr(CLIENT_ADDRESS);
            return request;
        }).header("X-Forwarded-For", "192.0.2.99")
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void shouldNotCountInvalidRequestBodyAsCredentialFailure() throws Exception {
        var account = registerAccount();
        performLogin(account.getEmail(), "short", CLIENT_ADDRESS).andExpect(status().isBadRequest());

        reachFailureLimit(account.getEmail(), CLIENT_ADDRESS);

        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isTooManyRequests());
    }

    @Test
    void shouldNotCountOrClearFailuresWhenInfrastructureFails() throws Exception {
        var account = registerAccount();
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        var loginRequest = new LoginRequest(account.getEmail(), PASSWORD);
        doThrow(new DataAccessResourceFailureException("Database is unavailable."))
                .when(authService).login(loginRequest);

        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isInternalServerError());

        doCallRealMethod().when(authService).login(loginRequest);
        failLogin(account.getEmail(), CLIENT_ADDRESS);
        performLogin(account.getEmail(), PASSWORD, CLIENT_ADDRESS).andExpect(status().isTooManyRequests());
        assertThat(accessTokenRepository.findAll()).isEmpty();
    }

    private void reachFailureLimit(String email, String clientAddress) throws Exception {
        failLogin(email, clientAddress);
        failLogin(email, clientAddress);
        failLogin(email, clientAddress);
        failLogin(email, clientAddress);
        failLogin(email, clientAddress);
    }

    private void failLogin(String email, String clientAddress) throws Exception {
        performLogin(email, WRONG_PASSWORD, clientAddress)
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.message").value("Invalid email or password."));
    }

    private ResultActions performLogin(String email, String password, String clientAddress) throws Exception {
        return mockMvc.perform(post(LOGIN_PATH).with(request -> {
            request.setRemoteAddr(clientAddress);
            return request;
        }).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new LoginRequest(email, password))));
    }

    private UserAccountEntity registerAccount() {
        var accountResponse = authService
                .register(new RegisterRequest(UUID.randomUUID() + "@example.com", PASSWORD, "Test Customer"));
        accountIds.add(accountResponse.id());
        var account = userAccountRepository.findById(accountResponse.id()).orElseThrow();
        customerIds.add(account.getCustomerId());
        return account;
    }
}
