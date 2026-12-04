package com.orders.messages.orders_demo.app.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

import jakarta.persistence.EntityManager;

@Transactional
@SpringBootTest
class PasswordResetTokenRepositoryIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String TOKEN_HASH = "a".repeat(64);
    private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T12:15:00Z");

    @Autowired
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;

    @Test
    void shouldPersistAndFindResetTokenWithAccountAndExpiration() {
        var account = persistAccount();
        var savedResetToken = passwordResetTokenRepository.saveAndFlush(createResetToken(account, TOKEN_HASH));
        entityManager.clear();

        var persistedResetToken = passwordResetTokenRepository.findByTokenHash(TOKEN_HASH).orElseThrow();

        assertThat(persistedResetToken).isNotSameAs(savedResetToken);
        assertThat(persistedResetToken.getId()).isEqualTo(savedResetToken.getId());
        assertThat(persistedResetToken.getAccount().getId()).isEqualTo(account.getId());
        assertThat(persistedResetToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(persistedResetToken.getCreatedAt()).isNotNull();
    }

    @Test
    void shouldRejectDuplicateResetHashAcrossAccounts() {
        var firstAccount = persistAccount();
        var otherAccount = persistAccount();
        passwordResetTokenRepository.saveAndFlush(createResetToken(firstAccount, TOKEN_HASH));

        assertThatThrownBy(() -> passwordResetTokenRepository.saveAndFlush(createResetToken(otherAccount, TOKEN_HASH)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("uk_password_reset_token_hash");
    }

    @Test
    void shouldDeleteOnlyTokensOfRequestedAccount() {
        var account = persistAccount();
        var otherAccount = persistAccount();
        var firstToken = passwordResetTokenRepository.saveAndFlush(createResetToken(account, TOKEN_HASH));
        var secondToken = passwordResetTokenRepository.saveAndFlush(createResetToken(account, "b".repeat(64)));
        var otherToken = passwordResetTokenRepository.saveAndFlush(createResetToken(otherAccount, "c".repeat(64)));

        passwordResetTokenRepository.deleteAllByAccountId(account.getId());
        entityManager.clear();

        assertThat(passwordResetTokenRepository.findById(firstToken.getId())).isEmpty();
        assertThat(passwordResetTokenRepository.findById(secondToken.getId())).isEmpty();
        assertThat(passwordResetTokenRepository.findById(otherToken.getId())).isPresent();
        assertThat(userAccountRepository.findById(account.getId())).isPresent();
    }

    @Test
    void shouldDeleteResetTokensWhenAccountIsDeleted() {
        var account = persistAccount();
        var resetToken = passwordResetTokenRepository.saveAndFlush(createResetToken(account, TOKEN_HASH));

        userAccountRepository.delete(account);
        userAccountRepository.flush();
        entityManager.clear();

        assertThat(passwordResetTokenRepository.findById(resetToken.getId())).isEmpty();
        assertThat(customerRepository.findById(account.getCustomerId())).isPresent();
    }

    @Test
    void shouldReturnEmptyForUnknownResetHash() {
        assertThat(passwordResetTokenRepository.findByTokenHash(TOKEN_HASH)).isEmpty();
    }

    private PasswordResetTokenEntity createResetToken(UserAccountEntity account, String tokenHash) {
        return PasswordResetTokenEntity.builder().account(account).tokenHash(tokenHash).expiresAt(EXPIRES_AT).build();
    }

    @Test
    void shouldDeleteExpiredAndExactlyDueTokensWhileKeepingFutureTokenAndAccount() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        var userAccount = persistAccount();
        var expiredToken = passwordResetTokenRepository.saveAndFlush(PasswordResetTokenEntity.builder()
                .account(userAccount).tokenHash("d".repeat(64)).expiresAt(expirationTime.minusSeconds(1)).build());
        var exactlyDueToken = passwordResetTokenRepository.saveAndFlush(PasswordResetTokenEntity.builder()
                .account(userAccount).tokenHash("e".repeat(64)).expiresAt(expirationTime).build());
        var futureToken = passwordResetTokenRepository.saveAndFlush(PasswordResetTokenEntity.builder()
                .account(userAccount).tokenHash("f".repeat(64)).expiresAt(expirationTime.plusSeconds(1)).build());
        entityManager.clear();

        int deletedTokens = passwordResetTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        entityManager.clear();

        assertThat(deletedTokens).isEqualTo(2);
        assertThat(passwordResetTokenRepository.findById(expiredToken.getId())).isEmpty();
        assertThat(passwordResetTokenRepository.findById(exactlyDueToken.getId())).isEmpty();
        assertThat(passwordResetTokenRepository.findById(futureToken.getId())).isPresent();
        assertThat(userAccountRepository.findById(userAccount.getId())).isPresent();
    }

    @Test
    void shouldReturnZeroWhenNoTokensAreDueForDeletion() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        var futureToken = passwordResetTokenRepository.saveAndFlush(PasswordResetTokenEntity.builder()
                .account(persistAccount()).tokenHash("f".repeat(64))
                .expiresAt(expirationTime.plusSeconds(1)).build());
        entityManager.clear();

        int deletedTokens = passwordResetTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        entityManager.clear();

        assertThat(deletedTokens).isZero();
        assertThat(passwordResetTokenRepository.findById(futureToken.getId())).isPresent();
    }

    private UserAccountEntity persistAccount() {
        String email = UUID.randomUUID() + "@example.com";
        var customer = customerRepository.saveAndFlush(new CustomerEntity(email, "Test Customer"));
        return userAccountRepository.saveAndFlush(UserAccountEntity.builder().customerId(customer.getId())
                .email(email).passwordHash("unused-password-hash").build());
    }
}
