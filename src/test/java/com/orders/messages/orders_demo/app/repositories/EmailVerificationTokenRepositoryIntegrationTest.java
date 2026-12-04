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
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

import jakarta.persistence.EntityManager;

@Transactional
@SpringBootTest
class EmailVerificationTokenRepositoryIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String TOKEN_HASH = "a".repeat(64);
    private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T12:15:00Z");

    @Autowired
    private EmailVerificationTokenRepository emailVerificationTokenRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;

    @Test
    void shouldPersistAndFindVerificationTokenWithAccountAndExpiration() {
        var account = persistAccount();
        var savedVerificationToken = emailVerificationTokenRepository
                .saveAndFlush(createVerificationToken(account, TOKEN_HASH));
        entityManager.clear();

        var persistedVerificationToken = emailVerificationTokenRepository.findByTokenHash(TOKEN_HASH).orElseThrow();

        assertThat(persistedVerificationToken).isNotSameAs(savedVerificationToken);
        assertThat(persistedVerificationToken.getId()).isEqualTo(savedVerificationToken.getId());
        assertThat(persistedVerificationToken.getAccount().getId()).isEqualTo(account.getId());
        assertThat(persistedVerificationToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(persistedVerificationToken.getCreatedAt()).isNotNull();
    }

    @Test
    void shouldRejectDuplicateVerificationHashAcrossAccounts() {
        var firstAccount = persistAccount();
        var otherAccount = persistAccount();
        emailVerificationTokenRepository.saveAndFlush(createVerificationToken(firstAccount, TOKEN_HASH));

        assertThatThrownBy(
                () -> emailVerificationTokenRepository.saveAndFlush(createVerificationToken(otherAccount, TOKEN_HASH)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("uk_email_verification_token_hash");
    }

    @Test
    void shouldDeleteOnlyTokensOfRequestedAccount() {
        var account = persistAccount();
        var otherAccount = persistAccount();
        var firstToken = emailVerificationTokenRepository.saveAndFlush(createVerificationToken(account, TOKEN_HASH));
        var secondToken = emailVerificationTokenRepository
                .saveAndFlush(createVerificationToken(account, "b".repeat(64)));
        var otherToken = emailVerificationTokenRepository
                .saveAndFlush(createVerificationToken(otherAccount, "c".repeat(64)));

        emailVerificationTokenRepository.deleteAllByAccountId(account.getId());
        entityManager.clear();

        assertThat(emailVerificationTokenRepository.findById(firstToken.getId())).isEmpty();
        assertThat(emailVerificationTokenRepository.findById(secondToken.getId())).isEmpty();
        assertThat(emailVerificationTokenRepository.findById(otherToken.getId())).isPresent();
        assertThat(userAccountRepository.findById(account.getId())).isPresent();
    }

    @Test
    void shouldDeleteVerificationTokensWhenAccountIsDeleted() {
        var account = persistAccount();
        var verificationToken = emailVerificationTokenRepository
                .saveAndFlush(createVerificationToken(account, TOKEN_HASH));

        userAccountRepository.delete(account);
        userAccountRepository.flush();
        entityManager.clear();

        assertThat(emailVerificationTokenRepository.findById(verificationToken.getId())).isEmpty();
        assertThat(customerRepository.findById(account.getCustomerId())).isPresent();
    }

    @Test
    void shouldReturnEmptyForUnknownVerificationHash() {
        assertThat(emailVerificationTokenRepository.findByTokenHash(TOKEN_HASH)).isEmpty();
    }

    private EmailVerificationTokenEntity createVerificationToken(UserAccountEntity account, String tokenHash) {
        return EmailVerificationTokenEntity.builder().account(account).tokenHash(tokenHash).expiresAt(EXPIRES_AT)
                .build();
    }

    @Test
    void shouldDeleteExpiredAndExactlyDueTokensWhileKeepingFutureTokenAndAccount() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        var userAccount = persistAccount();
        var expiredToken = emailVerificationTokenRepository.saveAndFlush(EmailVerificationTokenEntity.builder()
                .account(userAccount).tokenHash("d".repeat(64)).expiresAt(expirationTime.minusSeconds(1)).build());
        var exactlyDueToken = emailVerificationTokenRepository.saveAndFlush(EmailVerificationTokenEntity.builder()
                .account(userAccount).tokenHash("e".repeat(64)).expiresAt(expirationTime).build());
        var futureToken = emailVerificationTokenRepository.saveAndFlush(EmailVerificationTokenEntity.builder()
                .account(userAccount).tokenHash("f".repeat(64)).expiresAt(expirationTime.plusSeconds(1)).build());
        entityManager.clear();

        int deletedTokens = emailVerificationTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        entityManager.clear();

        assertThat(deletedTokens).isEqualTo(2);
        assertThat(emailVerificationTokenRepository.findById(expiredToken.getId())).isEmpty();
        assertThat(emailVerificationTokenRepository.findById(exactlyDueToken.getId())).isEmpty();
        assertThat(emailVerificationTokenRepository.findById(futureToken.getId())).isPresent();
        assertThat(userAccountRepository.findById(userAccount.getId())).isPresent();
    }

    @Test
    void shouldReturnZeroWhenNoTokensAreDueForDeletion() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        var futureToken = emailVerificationTokenRepository.saveAndFlush(EmailVerificationTokenEntity.builder()
                .account(persistAccount()).tokenHash("f".repeat(64))
                .expiresAt(expirationTime.plusSeconds(1)).build());
        entityManager.clear();

        int deletedTokens = emailVerificationTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        entityManager.clear();

        assertThat(deletedTokens).isZero();
        assertThat(emailVerificationTokenRepository.findById(futureToken.getId())).isPresent();
    }

    private UserAccountEntity persistAccount() {
        String email = UUID.randomUUID() + "@example.com";
        var customer = customerRepository.saveAndFlush(new CustomerEntity(email, "Test Customer"));
        return userAccountRepository.saveAndFlush(UserAccountEntity.builder().customerId(customer.getId())
                .email(email).passwordHash("unused-password-hash").build());
    }
}
