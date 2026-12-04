package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.api.ForgotPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.VerifyEmailRequest;
import com.orders.messages.orders_demo.app.auth.internal.AuthService;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationEmailSender;
import com.orders.messages.orders_demo.app.auth.internal.mail.PasswordResetEmailSender;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

@AutoConfigureMockMvc
@SpringBootTest(properties = {
        "app.auth.rate-limit.max-recovery-requests-per-ip=4",
        "app.auth.rate-limit.max-token-attempts=2"
})
class AuthRequestRateLimitIntegrationTest extends PostgresContainer {
    @MockitoBean
    private EmailVerificationEmailSender emailVerificationEmailSender;
    private static final AtomicInteger NEXT_CLIENT_ADDRESS = new AtomicInteger();
    private final String testClientAddress = "2001:db8::"
            + Integer.toHexString(NEXT_CLIENT_ADDRESS.incrementAndGet());

    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String PASSWORD = "correct-test-password";
    private static final String AUTH_PATH = "/api/v1/auth";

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
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @Autowired
    private EmailVerificationTokenRepository emailVerificationTokenRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @MockitoBean
    private Clock clock;
    @MockitoBean
    private PasswordResetEmailSender passwordResetEmailSender;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private BlockingQueue<String> verificationTokens;
    private BlockingQueue<String> resetTokens;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
        verificationTokens = new LinkedBlockingQueue<>();
        resetTokens = new LinkedBlockingQueue<>();
        doAnswer(invocation -> {
            verificationTokens.add(invocation.getArgument(1));
            return null;
        }).when(emailVerificationEmailSender).sendEmailVerification(any(), any(), any());
        doAnswer(invocation -> {
            resetTokens.add(invocation.getArgument(1));
            return null;
        }).when(passwordResetEmailSender).sendPasswordReset(any(), any(), any());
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
    void shouldLimitRegistrationEvenWhenPreviousRequestsFailWithoutCreatingAccountOrCustomer() throws Exception {
        var existingAccount = registerAccount();
        var duplicateRegisterRequest = new RegisterRequest(existingAccount.getEmail(), PASSWORD, "Customer");
        registerDuplicate(duplicateRegisterRequest);
        registerDuplicate(duplicateRegisterRequest);
        registerDuplicate(duplicateRegisterRequest);
        registerDuplicate(duplicateRegisterRequest);
        registerDuplicate(duplicateRegisterRequest);
        String newEmail = UUID.randomUUID() + "@example.com";
        var newRegisterRequest = new RegisterRequest(newEmail, PASSWORD, "Customer");

        performRequest("/register", newRegisterRequest)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "3600"))
                .andExpect(jsonPath("$.message").value("Too many authentication requests. Try again later."));

        assertThat(userAccountRepository.existsByEmail(newEmail)).isFalse();
        assertThat(customerRepository.existsByEmail(newEmail)).isFalse();
        assertThat(verificationTokens).isEmpty();
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(3600));
        performRequest("/register", newRegisterRequest).andExpect(status().isCreated());
        trackAccount(userAccountRepository.findByEmail(newEmail).orElseThrow());
        awaitToken(verificationTokens);
    }

    @Test
    void shouldLimitRecoveryByEmailWithoutGeneratingMoreResetLinks() throws Exception {
        var account = registerAccount();
        requestRecovery(account.getEmail());
        requestRecovery(account.getEmail());
        requestRecovery(account.getEmail());
        var resetTokenHashes = passwordResetTokenRepository.findAll().stream()
                .map(resetToken -> resetToken.getTokenHash()).toList();

        performRequest("/forgot-password", new ForgotPasswordRequest(account.getEmail()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "900"));

        assertThat(passwordResetTokenRepository.findAll()).extracting(resetToken -> resetToken.getTokenHash())
                .containsExactlyInAnyOrderElementsOf(resetTokenHashes);
        assertThat(resetTokens).isEmpty();
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(900));
        requestRecovery(account.getEmail());
    }

    @Test
    void shouldApplySameRecoveryLimitToUnknownEmailWithoutCreatingAccountOrCustomer() throws Exception {
        String unknownEmail = UUID.randomUUID() + "@example.com";
        var forgotPasswordRequest = new ForgotPasswordRequest(unknownEmail);
        performRequest("/forgot-password", forgotPasswordRequest).andExpect(status().isAccepted());
        performRequest("/forgot-password", forgotPasswordRequest).andExpect(status().isAccepted());
        performRequest("/forgot-password", forgotPasswordRequest).andExpect(status().isAccepted());

        performRequest("/forgot-password", forgotPasswordRequest)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "900"));

        assertThat(userAccountRepository.existsByEmail(unknownEmail)).isFalse();
        assertThat(customerRepository.existsByEmail(unknownEmail)).isFalse();
        assertThat(resetTokens).isEmpty();
    }

    @Test
    void shouldLimitRecoveryByIpEvenWhenEmailChanges() throws Exception {
        recoverUnknownEmail();
        recoverUnknownEmail();
        recoverUnknownEmail();
        recoverUnknownEmail();

        performRequest("/forgot-password", new ForgotPasswordRequest(UUID.randomUUID() + "@example.com"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "900"));

        assertThat(resetTokens).isEmpty();
    }

    @Test
    void shouldLimitResendsByAccountWithoutCreatingAnotherLinkUntilWindowExpires() throws Exception {
        var account = registerAccount();
        var loginResponse = authService.login(new LoginRequest(account.getEmail(), PASSWORD));
        mockMvc.perform(post(AUTH_PATH + "/resend-verification")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isAccepted());
        awaitToken(verificationTokens);
        var tokenIds = emailVerificationTokenRepository.findAll().stream().map(token -> token.getId()).toList();

        mockMvc.perform(post(AUTH_PATH + "/resend-verification").with(fromTestClient())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "60"));

        assertThat(emailVerificationTokenRepository.findAll()).extracting(token -> token.getId())
                .containsExactlyInAnyOrderElementsOf(tokenIds);
        assertThat(verificationTokens).isEmpty();
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        mockMvc.perform(post(AUTH_PATH + "/resend-verification")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + loginResponse.accessToken()))
                .andExpect(status().isAccepted());
        awaitToken(verificationTokens);
    }

    @Test
    void shouldKeepResetAndVerificationTokenBudgetsIndependent() throws Exception {
        var invalidResetRequest = new ResetPasswordRequest("unknown-token", "new-secure-password");
        performRequest("/reset-password", invalidResetRequest).andExpect(status().isBadRequest());
        performRequest("/reset-password", invalidResetRequest).andExpect(status().isBadRequest());
        performRequest("/reset-password", invalidResetRequest).andExpect(status().isTooManyRequests());
        var invalidVerificationRequest = new VerifyEmailRequest("unknown-token");

        performRequest("/verify-email", invalidVerificationRequest).andExpect(status().isBadRequest());
        performRequest("/verify-email", invalidVerificationRequest).andExpect(status().isBadRequest());
        performRequest("/verify-email", invalidVerificationRequest)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "60"));
    }

    @Test
    void shouldNotConsumeValidVerificationLinkWhenIpIsBlocked() throws Exception {
        var accountResponse = authService
                .register(new RegisterRequest(UUID.randomUUID() + "@example.com", PASSWORD, "Customer"));
        var account = userAccountRepository.findById(accountResponse.id()).orElseThrow();
        trackAccount(account);
        String validToken = awaitToken(verificationTokens);
        var invalidVerificationRequest = new VerifyEmailRequest("unknown-token");
        performRequest("/verify-email", invalidVerificationRequest).andExpect(status().isBadRequest());
        performRequest("/verify-email", invalidVerificationRequest).andExpect(status().isBadRequest());

        performRequest("/verify-email", new VerifyEmailRequest(validToken)).andExpect(status().isTooManyRequests());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isFalse();
        assertThat(emailVerificationTokenRepository.findByTokenHash(hashToken(validToken))).isPresent();
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        performRequest("/verify-email", new VerifyEmailRequest(validToken)).andExpect(status().isNoContent());
        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().isEmailVerified()).isTrue();
    }

    @Test
    void shouldNotConsumeValidResetLinkOrChangePasswordWhenIpIsBlocked() throws Exception {
        var account = registerAccount();
        performRequest("/forgot-password", new ForgotPasswordRequest(account.getEmail()))
                .andExpect(status().isAccepted());
        String validToken = awaitToken(resetTokens);
        var invalidResetRequest = new ResetPasswordRequest("unknown-token", "new-secure-password");
        performRequest("/reset-password", invalidResetRequest).andExpect(status().isBadRequest());
        performRequest("/reset-password", invalidResetRequest).andExpect(status().isBadRequest());
        var validResetRequest = new ResetPasswordRequest(validToken, "new-secure-password");

        performRequest("/reset-password", validResetRequest).andExpect(status().isTooManyRequests());

        assertThat(userAccountRepository.findById(account.getId()).orElseThrow().getPasswordHash())
                .isEqualTo(account.getPasswordHash());
        assertThat(passwordResetTokenRepository.findByTokenHash(hashToken(validToken))).isPresent();
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        performRequest("/reset-password", validResetRequest).andExpect(status().isNoContent());
        assertThat(passwordResetTokenRepository.findByTokenHash(hashToken(validToken))).isEmpty();
    }

    private ResultActions performRequest(String path, Object requestBody) throws Exception {
        return mockMvc.perform(post(AUTH_PATH + path).with(fromTestClient())
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(requestBody)));
    }

    private void registerDuplicate(RegisterRequest registerRequest) throws Exception {
        performRequest("/register", registerRequest).andExpect(status().isConflict());
    }

    private void requestRecovery(String email) throws Exception {
        performRequest("/forgot-password", new ForgotPasswordRequest(email)).andExpect(status().isAccepted());
        awaitToken(resetTokens);
    }

    private void recoverUnknownEmail() throws Exception {
        performRequest("/forgot-password", new ForgotPasswordRequest(UUID.randomUUID() + "@example.com"))
                .andExpect(status().isAccepted());
    }

    private UserAccountEntity registerAccount() throws Exception {
        var accountResponse = authService
                .register(new RegisterRequest(UUID.randomUUID() + "@example.com", PASSWORD, "Customer"));
        var account = userAccountRepository.findById(accountResponse.id()).orElseThrow();
        trackAccount(account);
        awaitToken(verificationTokens);
        return account;
    }

    private void trackAccount(UserAccountEntity account) {
        accountIds.add(account.getId());
        customerIds.add(account.getCustomerId());
    }

    private String awaitToken(BlockingQueue<String> deliveredTokens) throws Exception {
        String rawToken = deliveredTokens.poll(5, TimeUnit.SECONDS);
        assertThat(rawToken).as("Email must be sent after commit").isNotNull();
        return rawToken;
    }

    private String hashToken(String rawToken) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(rawToken.getBytes(StandardCharsets.UTF_8)));
    }

    private RequestPostProcessor fromTestClient() {
        return request -> {
            request.setRemoteAddr(testClientAddress);
            return request;
        };
    }
}
