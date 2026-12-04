package com.orders.messages.orders_demo.app.auth.internal.token_cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

import jakarta.persistence.EntityManager;

@SpringBootTest
class AuthTokenCleanupServiceIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final Instant EVALUATION_TIME = Instant.parse("2030-01-01T12:00:00Z");

    @Autowired
    private AuthTokenCleanupService authTokenCleanupService;
    @Autowired
    private AccessTokenRepository accessTokenRepository;
    @Autowired
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @MockitoSpyBean
    private EmailVerificationTokenRepository emailVerificationTokenRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @MockitoBean
    private Clock clock;

    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(EVALUATION_TIME);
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
    void deleteExpiredTokens_ShouldCommitDeletionAcrossAllTokenTypesAndKeepAccountsAndFutureTokens() {
        var expiredTokens = persistTokens(EVALUATION_TIME.minusSeconds(1));
        var exactlyDueTokens = persistTokens(EVALUATION_TIME);
        var futureTokens = persistTokens(EVALUATION_TIME.plusSeconds(1));

        authTokenCleanupService.deleteExpiredTokens();

        assertTokensDeleted(expiredTokens);
        assertTokensDeleted(exactlyDueTokens);
        assertTokensPresent(futureTokens);
        assertThat(userAccountRepository.findAllById(accountIds)).hasSize(3);
        assertThat(customerRepository.findAllById(customerIds)).hasSize(3);

        authTokenCleanupService.deleteExpiredTokens();

        assertTokensPresent(futureTokens);
    }

    @Test
    void deleteExpiredTokens_WhenLastRepositoryFails_ShouldRollBackEarlierDeletions() {
        var expiredTokens = persistTokens(EVALUATION_TIME.minusSeconds(1));
        var databaseFailure = new DataAccessResourceFailureException("Database unavailable.");
        doThrow(databaseFailure).when(emailVerificationTokenRepository)
                .deleteByExpiresAtLessThanEqual(EVALUATION_TIME);

        assertThatThrownBy(() -> authTokenCleanupService.deleteExpiredTokens()).isSameAs(databaseFailure);

        assertTokensPresent(expiredTokens);
        assertThat(userAccountRepository.findById(accountIds.getFirst())).isPresent();
    }

    private TokenIds persistTokens(Instant expiresAt) {
        return transactionTemplate.execute(transactionStatus -> {
            String email = UUID.randomUUID() + "@example.com";
            var customer = customerRepository.saveAndFlush(new CustomerEntity(email, "Test Customer"));
            customerIds.add(customer.getId());
            var account = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customer.getId()).email(email).passwordHash("encoded-password-hash").build());
            accountIds.add(account.getId());
            String tokenHash = UUID.randomUUID().toString().replace("-", "").repeat(2);
            var accessToken = accessTokenRepository.saveAndFlush(AccessTokenEntity.builder()
                    .account(account).tokenHash(tokenHash).expiresAt(expiresAt).build());
            var resetToken = passwordResetTokenRepository.saveAndFlush(PasswordResetTokenEntity.builder()
                    .account(account).tokenHash(tokenHash).expiresAt(expiresAt).build());
            var verificationToken = emailVerificationTokenRepository.saveAndFlush(EmailVerificationTokenEntity.builder()
                    .account(account).tokenHash(tokenHash).expiresAt(expiresAt).build());
            return new TokenIds(accessToken.getId(), resetToken.getId(), verificationToken.getId());
        });
    }

    private void assertTokensDeleted(TokenIds tokenIds) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            assertThat(accessTokenRepository.findById(tokenIds.accessTokenId())).isEmpty();
            assertThat(passwordResetTokenRepository.findById(tokenIds.resetTokenId())).isEmpty();
            assertThat(emailVerificationTokenRepository.findById(tokenIds.verificationTokenId())).isEmpty();
        });
    }

    private void assertTokensPresent(TokenIds tokenIds) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            assertThat(accessTokenRepository.findById(tokenIds.accessTokenId())).isPresent();
            assertThat(passwordResetTokenRepository.findById(tokenIds.resetTokenId())).isPresent();
            assertThat(emailVerificationTokenRepository.findById(tokenIds.verificationTokenId())).isPresent();
        });
    }

    private record TokenIds(UUID accessTokenId, UUID resetTokenId, UUID verificationTokenId) {
    }
}
