package com.orders.messages.orders_demo.app.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.hibernate.Hibernate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenEntity;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

import jakarta.persistence.EntityManager;

@Transactional
@SpringBootTest
class AccessTokenRepositoryIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String TOKEN_HASH = "a".repeat(64);
    private static final Instant EXPIRES_AT = Instant.parse("2030-01-01T12:30:00Z");

    @Autowired
    private AccessTokenRepository accessTokenRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void shouldPersistAndReloadTokenWithAllMappedFieldsAndGeneratedValues() {
        var userAccount = persistAccount();
        UUID accountId = userAccount.getId();
        var savedAccessToken = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, TOKEN_HASH));
        UUID tokenId = savedAccessToken.getId();
        entityManager.clear();

        var reloadedAccessToken = accessTokenRepository.findById(tokenId).orElseThrow();

        assertThat(reloadedAccessToken).isNotSameAs(savedAccessToken);
        assertThat(reloadedAccessToken.getId()).isNotNull().isEqualTo(tokenId);
        assertThat(reloadedAccessToken.getTokenHash()).isEqualTo(TOKEN_HASH);
        assertThat(reloadedAccessToken.getAccount().getId()).isEqualTo(accountId);
        assertThat(reloadedAccessToken.getCreatedAt()).isNotNull().isEqualTo(savedAccessToken.getCreatedAt());
        assertThat(reloadedAccessToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
    }

    @Test
    void shouldFindOnlyTokenMatchingRequestedHash() {
        var userAccount = persistAccount();
        var expectedAccessToken = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, TOKEN_HASH));
        accessTokenRepository.saveAndFlush(createAccessToken(userAccount, "b".repeat(64)));
        UUID expectedTokenId = expectedAccessToken.getId();
        entityManager.clear();

        var foundAccessToken = accessTokenRepository.findByTokenHash(TOKEN_HASH).orElseThrow();

        assertThat(foundAccessToken).isNotSameAs(expectedAccessToken);
        assertThat(foundAccessToken.getId()).isEqualTo(expectedTokenId);
        assertThat(foundAccessToken.getTokenHash()).isEqualTo(TOKEN_HASH);
    }

    @Test
    void shouldReturnEmptyWhenTokenHashDoesNotExist() {
        accessTokenRepository.saveAndFlush(createAccessToken(persistAccount(), TOKEN_HASH));
        entityManager.clear();

        var missingAccessToken = accessTokenRepository.findByTokenHash("b".repeat(64));

        assertThat(missingAccessToken).isEmpty();
    }

    @Test
    void shouldAllowMultipleTokensForSameAccount() {
        var userAccount = persistAccount();
        UUID accountId = userAccount.getId();
        UUID firstTokenId = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, TOKEN_HASH)).getId();
        UUID secondTokenId = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, "b".repeat(64))).getId();
        entityManager.clear();

        var firstAccessToken = accessTokenRepository.findById(firstTokenId).orElseThrow();
        var secondAccessToken = accessTokenRepository.findById(secondTokenId).orElseThrow();

        assertThat(firstTokenId).isNotEqualTo(secondTokenId);
        assertThat(firstAccessToken.getAccount().getId()).isEqualTo(accountId);
        assertThat(secondAccessToken.getAccount().getId()).isEqualTo(accountId);
        assertThat(firstAccessToken.getTokenHash()).isNotEqualTo(secondAccessToken.getTokenHash());
    }

    @Test
    void shouldRejectDuplicateTokenHashEvenForDifferentAccounts() {
        accessTokenRepository.saveAndFlush(createAccessToken(persistAccount(), TOKEN_HASH));
        var duplicateHashToken = createAccessToken(persistAccount(), TOKEN_HASH);

        assertThatThrownBy(() -> accessTokenRepository.saveAndFlush(duplicateHashToken))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("uk_token_hash");
    }

    @Test
    void shouldLoadAssociatedAccountLazilyWithinTransaction() {
        var userAccount = persistAccount();
        String accountEmail = userAccount.getEmail();
        UUID tokenId = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, TOKEN_HASH)).getId();
        entityManager.clear();
        var reloadedAccessToken = accessTokenRepository.findById(tokenId).orElseThrow();

        assertThat(Hibernate.isInitialized(reloadedAccessToken.getAccount())).isFalse();
        assertThat(reloadedAccessToken.getAccount().getEmail()).isEqualTo(accountEmail);
        assertThat(Hibernate.isInitialized(reloadedAccessToken.getAccount())).isTrue();
    }

    @Test
    void shouldRejectTokenReferencingMissingAccount() {
        UUID missingAccountId = UUID.randomUUID();
        var missingAccountReference = entityManager.getReference(UserAccountEntity.class, missingAccountId);
        var accessToken = createAccessToken(missingAccountReference, TOKEN_HASH);

        assertThatThrownBy(() -> accessTokenRepository.saveAndFlush(accessToken))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("foreign key constraint");
    }

    // JDBC is only used to bypass Java validation and exercise PostgreSQL NOT NULL constraints.
    @Test
    void shouldRejectNullAccountInDatabase() {
        UUID tokenId = accessTokenRepository.saveAndFlush(createAccessToken(persistAccount(), TOKEN_HASH)).getId();
        entityManager.clear();

        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE access_token SET account_id = NULL WHERE id = ?", tokenId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("null value in column \"account_id\"");
    }

    @Test
    void shouldRejectNullTokenHashInDatabase() {
        UUID tokenId = accessTokenRepository.saveAndFlush(createAccessToken(persistAccount(), TOKEN_HASH)).getId();
        entityManager.clear();

        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE access_token SET token_hash = NULL WHERE id = ?", tokenId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("null value in column \"token_hash\"");
    }

    @Test
    void shouldRejectNullExpirationInDatabase() {
        UUID tokenId = accessTokenRepository.saveAndFlush(createAccessToken(persistAccount(), TOKEN_HASH)).getId();
        entityManager.clear();

        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE access_token SET expires_at = NULL WHERE id = ?", tokenId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("null value in column \"expires_at\"");
    }

    @Test
    void shouldRejectTokenHashExceedingColumnLength() {
        var oversizedHashToken = createAccessToken(persistAccount(), "a".repeat(65));

        assertThatThrownBy(() -> accessTokenRepository.saveAndFlush(oversizedHashToken))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("value too long for type character varying(64)");
    }

    @Test
    void shouldDeleteTokenWithoutDeletingAccountOrOtherTokens() {
        var userAccount = persistAccount();
        UUID accountId = userAccount.getId();
        UUID deletedTokenId = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, TOKEN_HASH)).getId();
        UUID remainingTokenId = accessTokenRepository.saveAndFlush(createAccessToken(userAccount, "b".repeat(64)))
                .getId();
        entityManager.clear();

        accessTokenRepository.deleteById(deletedTokenId);
        accessTokenRepository.flush();
        entityManager.clear();

        assertThat(accessTokenRepository.findById(deletedTokenId)).isEmpty();
        assertThat(userAccountRepository.findById(accountId)).isPresent();
        assertThat(accessTokenRepository.findById(remainingTokenId)).isPresent();
    }

    @Test
    void shouldDeleteAllTokensOfDeletedAccountWithoutChangingOtherAccountOrItsTokens() {
        var deletedAccount = persistAccount();
        var remainingAccount = persistAccount();
        UUID deletedAccountId = deletedAccount.getId();
        UUID remainingAccountId = remainingAccount.getId();
        UUID firstDeletedTokenId = accessTokenRepository.saveAndFlush(
                createAccessToken(deletedAccount, TOKEN_HASH)).getId();
        UUID secondDeletedTokenId = accessTokenRepository.saveAndFlush(
                createAccessToken(deletedAccount, "b".repeat(64))).getId();
        UUID remainingTokenId = accessTokenRepository.saveAndFlush(
                createAccessToken(remainingAccount, "c".repeat(64))).getId();
        entityManager.clear();

        userAccountRepository.deleteById(deletedAccountId);
        userAccountRepository.flush();
        entityManager.clear();

        assertThat(userAccountRepository.findById(deletedAccountId)).isEmpty();
        assertThat(accessTokenRepository.findById(firstDeletedTokenId)).isEmpty();
        assertThat(accessTokenRepository.findById(secondDeletedTokenId)).isEmpty();
        var unchangedAccount = userAccountRepository.findById(remainingAccountId).orElseThrow();
        var unchangedAccessToken = accessTokenRepository.findById(remainingTokenId).orElseThrow();
        assertThat(unchangedAccount).usingRecursiveComparison().isEqualTo(remainingAccount);
        assertThat(unchangedAccessToken.getAccount().getId()).isEqualTo(remainingAccountId);
        assertThat(unchangedAccessToken.getTokenHash()).isEqualTo("c".repeat(64));
        assertThat(unchangedAccessToken.getExpiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(customerRepository.findById(deletedAccount.getCustomerId())).isPresent();
    }

    @Test
    void shouldDeleteExpiredAndExactlyDueTokensWhileKeepingFutureTokenAndAccount() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        var userAccount = persistAccount();
        var expiredToken = accessTokenRepository.saveAndFlush(AccessTokenEntity.builder()
                .account(userAccount).tokenHash("d".repeat(64)).expiresAt(expirationTime.minusSeconds(1)).build());
        var exactlyDueToken = accessTokenRepository.saveAndFlush(AccessTokenEntity.builder()
                .account(userAccount).tokenHash("e".repeat(64)).expiresAt(expirationTime).build());
        var futureToken = accessTokenRepository.saveAndFlush(AccessTokenEntity.builder()
                .account(userAccount).tokenHash("f".repeat(64)).expiresAt(expirationTime.plusSeconds(1)).build());
        entityManager.clear();

        int deletedTokens = accessTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        entityManager.clear();

        assertThat(deletedTokens).isEqualTo(2);
        assertThat(accessTokenRepository.findById(expiredToken.getId())).isEmpty();
        assertThat(accessTokenRepository.findById(exactlyDueToken.getId())).isEmpty();
        assertThat(accessTokenRepository.findById(futureToken.getId())).isPresent();
        assertThat(userAccountRepository.findById(userAccount.getId())).isPresent();
    }

    @Test
    void shouldReturnZeroWhenNoTokensAreDueForDeletion() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        var futureToken = accessTokenRepository.saveAndFlush(AccessTokenEntity.builder()
                .account(persistAccount()).tokenHash("f".repeat(64))
                .expiresAt(expirationTime.plusSeconds(1)).build());
        entityManager.clear();

        int deletedTokens = accessTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        entityManager.clear();

        assertThat(deletedTokens).isZero();
        assertThat(accessTokenRepository.findById(futureToken.getId())).isPresent();
    }

    private UserAccountEntity persistAccount() {
        String email = UUID.randomUUID() + "@example.com";
        UUID customerId = customerRepository.saveAndFlush(new CustomerEntity(email, "Test Customer")).getId();
        return userAccountRepository.saveAndFlush(UserAccountEntity.builder().customerId(customerId)
                .email(email).passwordHash("encoded-password-hash").build());
    }

    private AccessTokenEntity createAccessToken(UserAccountEntity userAccount, String tokenHash) {
        return AccessTokenEntity.builder().account(userAccount).tokenHash(tokenHash).expiresAt(EXPIRES_AT).build();
    }
}
