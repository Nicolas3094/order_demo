package com.orders.messages.orders_demo.app.auth.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;

class AccessTokenServiceIntegrationTest extends PostgresContainer {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");

    @Autowired
    private AccessTokenService accessTokenService;
    @Autowired
    private AccessTokenRepository accessTokenRepository;
    @Autowired
    private UserAccountRepository userAccountRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @MockitoBean
    private Clock clock;

    private final List<UUID> tokenIds = new ArrayList<>();
    private final List<UUID> accountIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(status -> {
            tokenIds.forEach(accessTokenRepository::deleteById);
            accessTokenRepository.flush();
            accountIds.forEach(userAccountRepository::deleteById);
            userAccountRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
        });
        tokenIds.clear();
        accountIds.clear();
        customerIds.clear();
    }

    @Test
    void shouldPersistTokenAndFindItUsingHashOfReturnedToken() {
        var userAccount = persistAccount();

        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        String expectedTokenHash = calculateSha256Hash(loginResponse.accessToken());

        transactionTemplate.executeWithoutResult(status -> {
            var persistedAccessToken = accessTokenRepository.findByTokenHash(expectedTokenHash).orElseThrow();
            tokenIds.add(persistedAccessToken.getId());

            assertThat(persistedAccessToken.getId()).isNotNull();
            assertThat(persistedAccessToken.getCreatedAt()).isNotNull();
            assertThat(persistedAccessToken.getTokenHash()).isEqualTo(expectedTokenHash);
            assertThat(persistedAccessToken.getTokenHash()).isNotEqualTo(loginResponse.accessToken());
            assertThat(accessTokenRepository.findByTokenHash(loginResponse.accessToken())).isEmpty();
        });
        assertThat(loginResponse.tokenType()).isEqualTo("Bearer");
        assertThat(loginResponse.accountId()).isEqualTo(userAccount.getId());
    }

    @Test
    void shouldPersistReturnedExpirationAndAssociateExistingAccount() {
        var userAccount = persistAccount();
        Instant expectedExpiration = FIXED_TIME.plus(Duration.ofMinutes(30));

        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        String tokenHash = calculateSha256Hash(loginResponse.accessToken());

        transactionTemplate.executeWithoutResult(status -> {
            var persistedAccessToken = accessTokenRepository.findByTokenHash(tokenHash).orElseThrow();
            tokenIds.add(persistedAccessToken.getId());

            assertThat(persistedAccessToken.getAccount().getId()).isEqualTo(userAccount.getId());
            assertThat(persistedAccessToken.getAccount().getEmail()).isEqualTo(userAccount.getEmail());
            assertThat(persistedAccessToken.getExpiresAt()).isEqualTo(expectedExpiration);
            assertThat(persistedAccessToken.getExpiresAt()).isEqualTo(loginResponse.expiresAt());
        });
        assertThat(loginResponse.expiresAt()).isEqualTo(expectedExpiration);
    }

    @Test
    void shouldAllowMultipleValidTokensForSameAccount() {
        var userAccount = persistAccount();

        var firstLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var secondLoginResponse = accessTokenService.generateLoginToken(userAccount);
        String firstTokenHash = calculateSha256Hash(firstLoginResponse.accessToken());
        String secondTokenHash = calculateSha256Hash(secondLoginResponse.accessToken());

        transactionTemplate.executeWithoutResult(status -> {
            var firstAccessToken = accessTokenRepository.findByTokenHash(firstTokenHash).orElseThrow();
            var secondAccessToken = accessTokenRepository.findByTokenHash(secondTokenHash).orElseThrow();
            tokenIds.add(firstAccessToken.getId());
            tokenIds.add(secondAccessToken.getId());

            assertThat(firstAccessToken.getId()).isNotEqualTo(secondAccessToken.getId());
            assertThat(firstAccessToken.getAccount().getId()).isEqualTo(userAccount.getId());
            assertThat(secondAccessToken.getAccount().getId()).isEqualTo(userAccount.getId());
            assertThat(firstAccessToken.getExpiresAt()).isAfter(FIXED_TIME);
            assertThat(secondAccessToken.getExpiresAt()).isAfter(FIXED_TIME);
        });
        assertThat(firstLoginResponse.accessToken()).isNotEqualTo(secondLoginResponse.accessToken());
    }

    @Test
    void shouldKeepTokensOfDifferentAccountsIndependent() {
        var firstUserAccount = persistAccount();
        var secondUserAccount = persistAccount();

        var firstLoginResponse = accessTokenService.generateLoginToken(firstUserAccount);
        var secondLoginResponse = accessTokenService.generateLoginToken(secondUserAccount);
        String firstTokenHash = calculateSha256Hash(firstLoginResponse.accessToken());
        String secondTokenHash = calculateSha256Hash(secondLoginResponse.accessToken());

        transactionTemplate.executeWithoutResult(status -> {
            var firstAccessToken = accessTokenRepository.findByTokenHash(firstTokenHash).orElseThrow();
            var secondAccessToken = accessTokenRepository.findByTokenHash(secondTokenHash).orElseThrow();
            tokenIds.add(firstAccessToken.getId());
            tokenIds.add(secondAccessToken.getId());

            assertThat(firstAccessToken.getAccount().getId()).isEqualTo(firstUserAccount.getId());
            assertThat(secondAccessToken.getAccount().getId()).isEqualTo(secondUserAccount.getId());
            assertThat(firstAccessToken.getTokenHash()).isNotEqualTo(secondAccessToken.getTokenHash());
            assertThat(firstAccessToken.getExpiresAt()).isEqualTo(firstLoginResponse.expiresAt());
            assertThat(secondAccessToken.getExpiresAt()).isEqualTo(secondLoginResponse.expiresAt());
        });
        assertThat(firstLoginResponse.accountId()).isEqualTo(firstUserAccount.getId());
        assertThat(secondLoginResponse.accountId()).isEqualTo(secondUserAccount.getId());
    }

    @Test
    void shouldRollBackNewTokenWhenCallerTransactionFails() {
        var userAccount = persistAccount();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            var loginResponse = accessTokenService.generateLoginToken(userAccount);
            accessTokenRepository.flush();
            String tokenHash = calculateSha256Hash(loginResponse.accessToken());
            var savedAccessToken = accessTokenRepository.findByTokenHash(tokenHash).orElseThrow();
            tokenIds.add(savedAccessToken.getId());
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        UUID rolledBackTokenId = tokenIds.getFirst();
        transactionTemplate.executeWithoutResult(status -> {
            assertThat(accessTokenRepository.findById(rolledBackTokenId)).isEmpty();
            assertThat(userAccountRepository.findById(userAccount.getId())).isPresent();
            assertThat(customerRepository.findById(userAccount.getCustomerId())).isPresent();
        });
    }

    private UserAccountEntity persistAccount() {
        return transactionTemplate.execute(status -> {
            String email = UUID.randomUUID() + "@example.com";
            var customer = customerRepository.saveAndFlush(new CustomerEntity(email, "Test Customer"));
            customerIds.add(customer.getId());
            var userAccount = userAccountRepository.saveAndFlush(UserAccountEntity.builder()
                    .customerId(customer.getId())
                    .email(email)
                    .passwordHash("encoded-password-hash")
                    .build());
            accountIds.add(userAccount.getId());
            return userAccount;
        });
    }

    private String calculateSha256Hash(String rawToken) {
        try {
            byte[] tokenBytes = rawToken.getBytes(StandardCharsets.UTF_8);
            byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256").digest(tokenBytes);
            return HexFormat.of().formatHex(tokenHashBytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }
}
