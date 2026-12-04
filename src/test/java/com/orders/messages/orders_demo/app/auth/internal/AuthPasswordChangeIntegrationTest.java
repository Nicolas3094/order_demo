package com.orders.messages.orders_demo.app.auth.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.ChangePasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;

@AutoConfigureMockMvc
@SpringBootTest
class AuthPasswordChangeIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;

    private static final String CURRENT_PASSWORD = "current-test-password";
    private static final String NEW_PASSWORD = "new-secure-test-password";
    private static final String PASSWORD_PATH = "/api/v1/auth/password";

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
    private PasswordEncoder passwordEncoder;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @MockitoSpyBean
    private AccessTokenService accessTokenService;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private UserAccountResponse registeredAccount;
    private LoginResponse currentLoginResponse;
    private LoginResponse otherLoginResponse;
    private String originalPasswordHash;

    @BeforeEach
    void setUp() throws Exception {
        registeredAccount = registerAccount();
        currentLoginResponse = loginThroughHttp(registeredAccount.email(), CURRENT_PASSWORD);
        otherLoginResponse = loginThroughHttp(registeredAccount.email(), CURRENT_PASSWORD);
        originalPasswordHash = transactionTemplate.execute(transactionStatus -> userAccountRepository
                .findById(registeredAccount.id()).orElseThrow().getPasswordHash());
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

    /*
     * Successful password changes
     */

    @Test
    void shouldChangePasswordWith204RevokeAllSessionsAndRequireNewCredentials() throws Exception {
        var changePasswordRequest = new ChangePasswordRequest(CURRENT_PASSWORD, NEW_PASSWORD);

        performPasswordChange(changePasswordRequest)
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
            assertThat(persistedAccount.getPasswordHash()).isNotEqualTo(originalPasswordHash)
                    .isNotEqualTo(NEW_PASSWORD);
            assertThat(passwordEncoder.matches(NEW_PASSWORD, persistedAccount.getPasswordHash())).isTrue();
            assertThat(passwordEncoder.matches(CURRENT_PASSWORD, persistedAccount.getPasswordHash())).isFalse();
            assertThat(persistedAccount.getCustomerId()).isEqualTo(currentLoginResponse.customerId());
            assertThat(persistedAccount.getEmail()).isEqualTo(registeredAccount.email());
            assertThat(persistedAccount.getRole()).isEqualTo(UserRole.CUSTOMER);
            assertThat(customerRepository.findById(persistedAccount.getCustomerId()).orElseThrow().getStatus())
                    .isEqualTo(CustomerStatus.ACTIVE);
        });
        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenWasDeleted(otherLoginResponse.accessToken());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + currentLoginResponse.accessToken()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + otherLoginResponse.accessToken()))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                        objectMapper.writeValueAsString(new LoginRequest(registeredAccount.email(), CURRENT_PASSWORD))))
                .andExpect(status().isUnauthorized());
        var newLoginResponse = loginThroughHttp(registeredAccount.email(), NEW_PASSWORD);
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + newLoginResponse.accessToken()))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(ints = { 12, 128 })
    void shouldAcceptNewPasswordAtAllowedLengthBoundaries(int passwordLength) throws Exception {
        String newPassword = "N".repeat(passwordLength);
        var changePasswordRequest = new ChangePasswordRequest(CURRENT_PASSWORD, newPassword);

        performPasswordChange(changePasswordRequest)
                .andExpect(status().isNoContent());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
            assertThat(passwordEncoder.matches(newPassword, persistedAccount.getPasswordHash())).isTrue();
        });
        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenWasDeleted(otherLoginResponse.accessToken());
    }

    @Test
    void shouldChangeOnlyAuthenticatedAccountsPasswordDespiteAccountIdInBody() throws Exception {
        var otherAccount = registerAccount();
        var otherAccountLoginResponse = loginThroughHttp(otherAccount.email(), CURRENT_PASSWORD);
        var changePasswordJson = objectMapper.createObjectNode()
                .put("currentPassword", CURRENT_PASSWORD)
                .put("newPassword", NEW_PASSWORD)
                .put("accountId", otherAccount.id().toString());

        mockMvc.perform(patch(PASSWORD_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + currentLoginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changePasswordJson)))
                .andExpect(status().isNoContent());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var changedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
            var unchangedAccount = userAccountRepository.findById(otherAccount.id()).orElseThrow();
            assertThat(passwordEncoder.matches(NEW_PASSWORD, changedAccount.getPasswordHash())).isTrue();
            assertThat(passwordEncoder.matches(CURRENT_PASSWORD, unchangedAccount.getPasswordHash())).isTrue();
        });
        assertTokenWasDeleted(currentLoginResponse.accessToken());
        assertTokenWasDeleted(otherLoginResponse.accessToken());
        assertTokenStillWorks(otherAccountLoginResponse.accessToken());
    }

    /*
     * Credentials and validation
     */

    @Test
    void shouldRejectIncorrectCurrentPasswordWithoutChangingHashOrSessions() throws Exception {
        var changePasswordRequest = new ChangePasswordRequest("wrong-current-password", NEW_PASSWORD);

        performPasswordChange(changePasswordRequest)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid email or password."));

        assertPasswordAndSessionsUnchanged();
    }

    @Test
    void shouldRejectSamePasswordWithoutChangingHashOrSessions() throws Exception {
        var changePasswordRequest = new ChangePasswordRequest(CURRENT_PASSWORD, CURRENT_PASSWORD);

        performPasswordChange(changePasswordRequest)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("New password must be different from the current password."));

        assertPasswordAndSessionsUnchanged();
    }

    @ParameterizedTest
    @MethodSource("invalidPasswordRequests")
    void shouldRejectInvalidPasswordRequestWithoutChangingHashOrSessions(
            ChangePasswordRequest changePasswordRequest, String expectedMessage) throws Exception {
        performPasswordChange(changePasswordRequest)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(expectedMessage))
                .andExpect(jsonPath("$.path").value(PASSWORD_PATH));

        assertPasswordAndSessionsUnchanged();
    }

    @Test
    void shouldRejectPasswordChangeWithoutTokenWithoutChangingHashOrSessions() throws Exception {
        var changePasswordRequest = new ChangePasswordRequest(CURRENT_PASSWORD, NEW_PASSWORD);

        mockMvc.perform(patch(PASSWORD_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changePasswordRequest)))
                .andExpect(status().isUnauthorized());

        assertPasswordAndSessionsUnchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = { "Bearer unknown-token", "Bearer ", "Basic credentials" })
    void shouldRejectInvalidAuthorizationWithoutChangingHashOrSessions(String authorizationHeader) throws Exception {
        var changePasswordRequest = new ChangePasswordRequest(CURRENT_PASSWORD, NEW_PASSWORD);

        mockMvc.perform(patch(PASSWORD_PATH)
                .header(HttpHeaders.AUTHORIZATION, authorizationHeader)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changePasswordRequest)))
                .andExpect(status().isUnauthorized());

        assertPasswordAndSessionsUnchanged();
    }

    /*
     * Atomicity
     */

    @Test
    void shouldRollBackNewPasswordAndTokenDeletionWhenRevocationFails() throws Exception {
        var changePasswordRequest = new ChangePasswordRequest(CURRENT_PASSWORD, NEW_PASSWORD);
        doAnswer(invocation -> {
            // Delete the tokens, then fail so the outer password transaction must undo both changes.
            invocation.callRealMethod();
            throw new DataAccessResourceFailureException("Token deletion failed after executing.");
        }).when(accessTokenService).revokeAllTokens(registeredAccount.id());

        performPasswordChange(changePasswordRequest)
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Unexpected server error."));

        assertPasswordAndSessionsUnchanged();
    }

    private ResultActions performPasswordChange(ChangePasswordRequest changePasswordRequest) throws Exception {
        return mockMvc.perform(patch(PASSWORD_PATH)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + currentLoginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(changePasswordRequest)));
    }

    private void assertPasswordAndSessionsUnchanged() throws Exception {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedAccount = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
            assertThat(persistedAccount.getPasswordHash()).isEqualTo(originalPasswordHash);
        });
        assertTokenStillWorks(currentLoginResponse.accessToken());
        assertTokenStillWorks(otherLoginResponse.accessToken());
    }

    private void assertTokenWasDeleted(String rawToken) throws Exception {
        String tokenHash = calculateSha256Hash(rawToken);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findByTokenHash(tokenHash)).isEmpty();
        });
    }

    private void assertTokenStillWorks(String rawToken) throws Exception {
        String tokenHash = calculateSha256Hash(rawToken);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findByTokenHash(tokenHash)).isPresent();
        });
        mockMvc.perform(get("/api/v1/products")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + rawToken))
                .andExpect(status().isOk());
    }

    private UserAccountResponse registerAccount() {
        var registerRequest = new RegisterRequest(UUID.randomUUID() + "@example.com", CURRENT_PASSWORD,
                "Test Customer");
        var accountResponse = authService.register(registerRequest);
        accountIds.add(accountResponse.id());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            customerIds.add(userAccountRepository.findById(accountResponse.id()).orElseThrow().getCustomerId());
        });
        return accountResponse;
    }

    private LoginResponse loginThroughHttp(String accountEmail, String password) throws Exception {
        var loginRequest = new LoginRequest(accountEmail, password);
        var loginResult = mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readValue(loginResult.getResponse().getContentAsString(), LoginResponse.class);
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256")
                .digest(rawToken.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(tokenHashBytes);
    }

    private static Stream<Arguments> invalidPasswordRequests() {
        return Stream.of(
                Arguments.of(new ChangePasswordRequest(null, NEW_PASSWORD), "Current password is required."),
                Arguments.of(new ChangePasswordRequest("", NEW_PASSWORD), "Current password is required."),
                Arguments.of(new ChangePasswordRequest(" ", NEW_PASSWORD), "Current password is required."),
                Arguments.of(new ChangePasswordRequest("a".repeat(11), NEW_PASSWORD),
                        "Current password must contain between 12 and 128 characters."),
                Arguments.of(new ChangePasswordRequest("a".repeat(129), NEW_PASSWORD),
                        "Current password must contain between 12 and 128 characters."),
                Arguments.of(new ChangePasswordRequest(CURRENT_PASSWORD, null), "New password is required."),
                Arguments.of(new ChangePasswordRequest(CURRENT_PASSWORD, ""), "New password is required."),
                Arguments.of(new ChangePasswordRequest(CURRENT_PASSWORD, " "), "New password is required."),
                Arguments.of(new ChangePasswordRequest(CURRENT_PASSWORD, "a".repeat(11)),
                        "New password must contain between 12 and 128 characters."),
                Arguments.of(new ChangePasswordRequest(CURRENT_PASSWORD, "a".repeat(129)),
                        "New password must contain between 12 and 128 characters."));
    }
}
