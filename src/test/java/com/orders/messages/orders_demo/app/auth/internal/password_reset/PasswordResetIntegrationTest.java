package com.orders.messages.orders_demo.app.auth.internal.password_reset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mail.MailSendException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.ChangePasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.ForgotPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;
import com.orders.messages.orders_demo.app.auth.internal.AuthService;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordResetTokenException;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.auth.internal.mail.PasswordResetEmailSender;
import com.orders.messages.orders_demo.app.auth.internal.mail.PasswordResetRequested;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

@AutoConfigureMockMvc
@SpringBootTest
class PasswordResetIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;
    private static final AtomicInteger NEXT_CLIENT_ADDRESS = new AtomicInteger();
    private final String testClientAddress = "2001:db8::"
            + Integer.toHexString(NEXT_CLIENT_ADDRESS.incrementAndGet());

    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String PASSWORD = "current-test-password";
    private static final String NEW_PASSWORD = "new-secure-test-password";
    private static final String FORGOT_PATH = "/api/v1/auth/forgot-password";
    private static final String RESET_PATH = "/api/v1/auth/reset-password";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private AuthService authService;
    @Autowired
    private PasswordResetService passwordResetService;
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
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @MockitoSpyBean
    private AccessTokenService accessTokenService;
    @MockitoBean
    private PasswordResetEmailSender passwordResetEmailSender;
    @MockitoBean
    private Clock clock;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private BlockingQueue<PasswordResetRequested> deliveredEmails;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
        deliveredEmails = new LinkedBlockingQueue<>();
        doAnswer(invocation -> {
            deliveredEmails.add(new PasswordResetRequested(
                    invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
            return null;
        }).when(passwordResetEmailSender).sendPasswordReset(anyString(), anyString(), any(Instant.class));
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
     * Request recovery
     */

    @Test
    void shouldAcceptKnownAndUnknownEmailWithSameEmptyResponseWithoutAuthentication() throws Exception {
        var account = registerAccount();

        performForgotPassword(account.getEmail()).andExpect(status().isAccepted()).andExpect(content().string(""));
        var deliveredEmail = awaitEmail();
        performForgotPassword("unknown@example.com").andExpect(status().isAccepted()).andExpect(content().string(""));

        assertThat(deliveredEmail.email()).isEqualTo(account.getEmail());
        assertThat(deliveredEmail.rawToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(deliveredEmail.expiresAt()).isEqualTo(FIXED_TIME.plus(Duration.ofMinutes(15)));
        var storedResetToken = readResetToken(deliveredEmail.rawToken());
        assertThat(storedResetToken.getTokenHash()).isNotEqualTo(deliveredEmail.rawToken());
        assertThat(storedResetToken.getExpiresAt()).isEqualTo(deliveredEmail.expiresAt());
        assertThat(userAccountRepository.findByEmail("unknown@example.com")).isEmpty();
    }

    @Test
    void shouldNotSendEmailOrPersistTokenWhenRequestTransactionRollsBack() {
        var account = registerAccount();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(transactionStatus -> {
            passwordResetService.requestPasswordReset(account.getEmail());
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        assertThat(passwordResetTokenRepository.findAll()).isEmpty();
        verifyNoInteractions(passwordResetEmailSender);
    }

    @Test
    void shouldKeepAcceptedResponseWhenLocalMailboxIsUnavailable() throws Exception {
        var account = registerAccount();
        doAnswer(invocation -> {
            deliveredEmails.add(new PasswordResetRequested(
                    invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
            throw new MailSendException("Mailpit is unavailable.");
        }).when(passwordResetEmailSender).sendPasswordReset(anyString(), anyString(), any(Instant.class));

        performForgotPassword(account.getEmail()).andExpect(status().isAccepted());

        var attemptedEmail = awaitEmail();
        assertThat(readResetToken(attemptedEmail.rawToken())).isNotNull();
        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
                .isEqualTo(account.getPasswordHash());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "invalid-email" })
    void shouldRejectMalformedEmailWithoutCreatingTokenOrSendingEmail(String invalidEmail) throws Exception {
        performForgotPassword(invalidEmail).andExpect(status().isBadRequest());

        assertThat(passwordResetTokenRepository.findAll()).isEmpty();
        verifyNoInteractions(passwordResetEmailSender);
    }

    /*
     * Consume recovery token
     */

    @Test
    void shouldResetPasswordWithoutLoginConsumeAllLinksAndRevokeAllSessions() throws Exception {
        var account = registerAccount();
        var firstLoginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var secondLoginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var firstResetEmail = requestResetEmail(account.getEmail());
        var secondResetEmail = requestResetEmail(account.getEmail());

        performResetPassword(firstResetEmail.rawToken(), NEW_PASSWORD)
                .andExpect(status().isNoContent()).andExpect(content().string(""));

        var changedAccount = userAccountRepository.findById(account.getId()).orElseThrow();
        assertThat(passwordEncoder.matches(NEW_PASSWORD, changedAccount.getPasswordHash())).isTrue();
        assertThat(passwordEncoder.matches(PASSWORD, changedAccount.getPasswordHash())).isFalse();
        assertThat(changedAccount.getCustomerId()).isEqualTo(account.getCustomerId());
        assertThat(changedAccount.getEmail()).isEqualTo(account.getEmail());
        assertThat(changedAccount.getRole()).isEqualTo(account.getRole());
        assertResetTokenWasDeleted(firstResetEmail.rawToken());
        assertResetTokenWasDeleted(secondResetEmail.rawToken());
        assertAccessTokenWasDeleted(firstLoginResponse.accessToken());
        assertAccessTokenWasDeleted(secondLoginResponse.accessToken());
        mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new LoginRequest(account.getEmail(), PASSWORD))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new LoginRequest(account.getEmail(), NEW_PASSWORD))))
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectReusingConsumedTokenWithoutChangingPasswordAgain() throws Exception {
        var account = registerAccount();
        var resetEmail = requestResetEmail(account.getEmail());
        performResetPassword(resetEmail.rawToken(), NEW_PASSWORD).andExpect(status().isNoContent());
        String savedPasswordHash = userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash();

        performResetPassword(resetEmail.rawToken(), "another-new-password")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid or expired password reset token."));

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
                .isEqualTo(savedPasswordHash);
    }

    @ParameterizedTest
    @ValueSource(longs = { 0, 1 })
    void shouldRejectExpiredTokenAtOrAfterDeadlineWithoutChangingAccountOrSessions(long secondsAfterDeadline)
            throws Exception {
        var account = registerAccount();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var resetEmail = requestResetEmail(account.getEmail());
        when(clock.instant()).thenReturn(resetEmail.expiresAt().plusSeconds(secondsAfterDeadline));

        performResetPassword(resetEmail.rawToken(), NEW_PASSWORD)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid or expired password reset token."));

        assertAccountAndSessionUnchanged(account, loginResponse.accessToken());
        assertThat(readResetToken(resetEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldAcceptTokenOneNanosecondBeforeDeadline() throws Exception {
        var account = registerAccount();
        var resetEmail = requestResetEmail(account.getEmail());
        when(clock.instant()).thenReturn(resetEmail.expiresAt().minusNanos(1));

        performResetPassword(resetEmail.rawToken(), NEW_PASSWORD).andExpect(status().isNoContent());

        assertResetTokenWasDeleted(resetEmail.rawToken());
    }

    @Test
    void shouldRejectUnknownTokenWithoutChangingAccountOrSessions() throws Exception {
        var account = registerAccount();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));

        performResetPassword("unknown-token", NEW_PASSWORD)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid or expired password reset token."));

        assertAccountAndSessionUnchanged(account, loginResponse.accessToken());
    }

    @Test
    void shouldRejectSamePasswordWithoutConsumingRecoveryLinkOrSessions() throws Exception {
        var account = registerAccount();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var resetEmail = requestResetEmail(account.getEmail());

        performResetPassword(resetEmail.rawToken(), PASSWORD).andExpect(status().isBadRequest());

        assertAccountAndSessionUnchanged(account, loginResponse.accessToken());
        assertThat(readResetToken(resetEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldLeaveOtherAccountsPasswordLinksAndSessionsUnchanged() throws Exception {
        var account = registerAccount();
        var otherAccount = registerAccount();
        var otherLoginResponse = authService.login(new LoginRequest(otherAccount.getEmail(), PASSWORD));
        var resetEmail = requestResetEmail(account.getEmail());
        var otherResetEmail = requestResetEmail(otherAccount.getEmail());

        performResetPassword(resetEmail.rawToken(), NEW_PASSWORD).andExpect(status().isNoContent());

        assertAccountAndSessionUnchanged(otherAccount, otherLoginResponse.accessToken());
        assertThat(readResetToken(otherResetEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldInvalidateRecoveryLinkAfterAuthenticatedPasswordChange() throws Exception {
        var account = registerAccount();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var resetEmail = requestResetEmail(account.getEmail());

        mockMvc.perform(patch("/api/v1/auth/password")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new ChangePasswordRequest(PASSWORD, NEW_PASSWORD))))
                .andExpect(status().isNoContent());

        performResetPassword(resetEmail.rawToken(), "another-new-password").andExpect(status().isBadRequest());
        assertResetTokenWasDeleted(resetEmail.rawToken());
        assertThat(passwordEncoder.matches(NEW_PASSWORD,
                userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash())).isTrue();
    }

    @Test
    void shouldRollBackPasswordLinksAndSessionsWhenRevocationFails() throws Exception {
        var account = registerAccount();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        var resetEmail = requestResetEmail(account.getEmail());
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new DataAccessResourceFailureException("Token deletion failed after executing.");
        }).when(accessTokenService).revokeAllTokens(account.getId());

        performResetPassword(resetEmail.rawToken(), NEW_PASSWORD).andExpect(status().isInternalServerError());

        assertAccountAndSessionUnchanged(account, loginResponse.accessToken());
        assertThat(readResetToken(resetEmail.rawToken())).isNotNull();
    }

    @ParameterizedTest
    @MethodSource("invalidResetRequests")
    void shouldRejectInvalidResetRequestWithoutConsumingLink(ResetPasswordRequest resetPasswordRequest)
            throws Exception {
        var account = registerAccount();
        var resetEmail = requestResetEmail(account.getEmail());

        mockMvc.perform(post(RESET_PATH).with(fromTestClient()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(resetPasswordRequest)))
                .andExpect(status().isBadRequest());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
                .isEqualTo(account.getPasswordHash());
        assertThat(readResetToken(resetEmail.rawToken())).isNotNull();
    }

    @Test
    void shouldAllowOnlyOneConcurrentResetUsingSameToken() throws Exception {
        var account = registerAccount();
        var resetEmail = requestResetEmail(account.getEmail());
        String tokenHash = calculateSha256Hash(resetEmail.rawToken());
        var initialTokenReads = new CountDownLatch(2);
        var originalRepositoryAnswer = mockingDetails(passwordResetTokenRepository)
                .getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            var tokenSnapshot = originalRepositoryAnswer.answer(invocation);
            initialTokenReads.countDown();
            assertThat(initialTokenReads.await(10, TimeUnit.SECONDS)).isTrue();
            return tokenSnapshot;
        }).when(passwordResetTokenRepository).findByTokenHash(tokenHash);
        var resetExecutor = Executors.newFixedThreadPool(2);
        try {
            var firstResetFuture = resetExecutor.submit(() -> tryResetPassword(resetEmail.rawToken(), NEW_PASSWORD));
            var secondResetFuture = resetExecutor
                    .submit(() -> tryResetPassword(resetEmail.rawToken(), "another-new-password"));

            assertThat(List.of(firstResetFuture.get(20, TimeUnit.SECONDS), secondResetFuture.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            resetExecutor.shutdownNow();
            assertThat(resetExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertResetTokenWasDeleted(resetEmail.rawToken());
        String savedHash = userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash();
        assertThat(savedHash).satisfiesAnyOf(
                hash -> assertThat(passwordEncoder.matches(NEW_PASSWORD, hash)).isTrue(),
                hash -> assertThat(passwordEncoder.matches("another-new-password", hash)).isTrue());
    }

    private boolean tryResetPassword(String rawToken, String newPassword) {
        try {
            passwordResetService.resetPassword(new ResetPasswordRequest(rawToken, newPassword));
            return true;
        } catch (InvalidPasswordResetTokenException exception) {
            return false;
        }
    }

    private UserAccountEntity registerAccount() {
        var registeredAccount = authService.register(new RegisterRequest(
                UUID.randomUUID() + "@example.com", PASSWORD, "Test Customer"));
        accountIds.add(registeredAccount.id());
        var account = userAccountRepository.findById(registeredAccount.id()).orElseThrow();
        customerIds.add(account.getCustomerId());
        return account;
    }

    private PasswordResetRequested requestResetEmail(String email) throws Exception {
        performForgotPassword(email).andExpect(status().isAccepted());
        return awaitEmail();
    }

    private PasswordResetRequested awaitEmail() throws Exception {
        var deliveredEmail = deliveredEmails.poll(5, TimeUnit.SECONDS);
        assertThat(deliveredEmail).as("Recovery email must be sent after commit").isNotNull();
        return deliveredEmail;
    }

    private ResultActions performForgotPassword(String email) throws Exception {
        return mockMvc.perform(post(FORGOT_PATH).with(fromTestClient()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new ForgotPasswordRequest(email))));
    }

    private ResultActions performResetPassword(String rawToken, String newPassword) throws Exception {
        return mockMvc.perform(post(RESET_PATH).with(fromTestClient()).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new ResetPasswordRequest(rawToken, newPassword))));
    }

    private PasswordResetTokenEntity readResetToken(String rawToken) throws Exception {
        return passwordResetTokenRepository.findByTokenHash(calculateSha256Hash(rawToken)).orElseThrow();
    }

    private void assertResetTokenWasDeleted(String rawToken) throws Exception {
        assertThat(passwordResetTokenRepository.findByTokenHash(calculateSha256Hash(rawToken))).isEmpty();
    }

    private void assertAccessTokenWasDeleted(String rawToken) throws Exception {
        assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(rawToken))).isEmpty();
    }

    private void assertAccountAndSessionUnchanged(UserAccountEntity account, String rawAccessToken) throws Exception {
        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
                .isEqualTo(account.getPasswordHash());
        assertThat(accessTokenService.authenticate(rawAccessToken).accountId()).isEqualTo(account.getId());
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(rawToken.getBytes(StandardCharsets.UTF_8)));
    }

    private static Stream<Arguments> invalidResetRequests() {
        return Stream.of(
                Arguments.of(new ResetPasswordRequest(null, NEW_PASSWORD)),
                Arguments.of(new ResetPasswordRequest("", NEW_PASSWORD)),
                Arguments.of(new ResetPasswordRequest("a".repeat(257), NEW_PASSWORD)),
                Arguments.of(new ResetPasswordRequest("token", null)),
                Arguments.of(new ResetPasswordRequest("token", " ")),
                Arguments.of(new ResetPasswordRequest("token", "a".repeat(11))),
                Arguments.of(new ResetPasswordRequest("token", "a".repeat(129))));
    }

    private RequestPostProcessor fromTestClient() {
        return request -> {
            request.setRemoteAddr(testClientAddress);
            return request;
        };
    }
}
