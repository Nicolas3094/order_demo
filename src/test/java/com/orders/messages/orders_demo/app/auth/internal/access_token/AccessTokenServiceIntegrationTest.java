package com.orders.messages.orders_demo.app.auth.internal.access_token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidAccessTokenException;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;

@SpringBootTest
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
        assertThat(loginResponse.customerId()).isEqualTo(userAccount.getCustomerId());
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
        assertThat(firstLoginResponse.customerId()).isEqualTo(firstUserAccount.getCustomerId());
        assertThat(secondLoginResponse.customerId()).isEqualTo(secondUserAccount.getCustomerId());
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

    /*
     * AUTHENTICATE
     */

    @Test
    void authenticate_WhenIssuedTokenIsValid_ShouldReturnIdentityWithoutChangingToken() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());

        var authenticatedUser = accessTokenService.authenticate(loginResponse.accessToken());

        assertThat(authenticatedUser.accountId()).isEqualTo(userAccount.getId());
        assertThat(authenticatedUser.customerId()).isEqualTo(userAccount.getCustomerId());
        assertThat(authenticatedUser.email()).isEqualTo(userAccount.getEmail());
        assertThat(authenticatedUser.role()).isEqualTo(UserRole.CUSTOMER);
        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
    }

    @Test
    void authenticate_WhenTokenWasNeverIssued_ShouldRejectAndKeepExistingTokenValid() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());
        String unknownToken = "unknown-token-that-was-never-issued";

        assertThatThrownBy(() -> accessTokenService.authenticate(unknownToken))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
        assertThat(accessTokenService.authenticate(loginResponse.accessToken()).accountId())
                .isEqualTo(userAccount.getId());
        transactionTemplate.executeWithoutResult(status -> {
            assertThat(accessTokenRepository.findByTokenHash(calculateSha256Hash(unknownToken))).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(longs = { 0, 1 })
    void authenticate_WhenTokenExpiresExactlyNowOrHasExpired_ShouldRejectWithoutDeletingToken(
            long secondsAfterExpiration) {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());
        when(clock.instant()).thenReturn(loginResponse.expiresAt().plusSeconds(secondsAfterExpiration));

        assertThatThrownBy(() -> accessTokenService.authenticate(loginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
    }

    @Test
    void authenticate_WhenTokenExpiresOneNanosecondLater_ShouldAcceptWithoutRenewingToken() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());
        when(clock.instant()).thenReturn(loginResponse.expiresAt().minusNanos(1));

        var authenticatedUser = accessTokenService.authenticate(loginResponse.accessToken());

        assertThat(authenticatedUser.accountId()).isEqualTo(userAccount.getId());
        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
    }

    @Test
    void authenticate_WhenCustomerIsBlockedAfterTokenWasIssued_ShouldRejectExistingTokenWithoutChangingData() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());
        transactionTemplate.executeWithoutResult(status -> {
            var customer = customerRepository.findById(userAccount.getCustomerId()).orElseThrow();
            customer.deactivate();
            customerRepository.saveAndFlush(customer);
        });

        assertThatThrownBy(() -> accessTokenService.authenticate(loginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
        transactionTemplate.executeWithoutResult(status -> {
            var unchangedAccount = userAccountRepository.findById(userAccount.getId()).orElseThrow();
            var blockedCustomer = customerRepository.findById(userAccount.getCustomerId()).orElseThrow();
            assertThat(unchangedAccount).usingRecursiveComparison().isEqualTo(userAccount);
            assertThat(blockedCustomer.getStatus()).isEqualTo(CustomerStatus.BLOCKED);
        });
    }

    @Test
    void authenticate_WhenAssociatedCustomerWasDeleted_ShouldRejectWithoutChangingAccountOrToken() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());
        customerRepository.deleteById(userAccount.getCustomerId());

        assertThatThrownBy(() -> accessTokenService.authenticate(loginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
        transactionTemplate.executeWithoutResult(status -> {
            var unchangedAccount = userAccountRepository.findById(userAccount.getId()).orElseThrow();
            assertThat(unchangedAccount).usingRecursiveComparison().isEqualTo(userAccount);
            assertThat(customerRepository.existsById(userAccount.getCustomerId())).isFalse();
        });
    }

    @Test
    void authenticate_WhenAccountRoleChanges_ShouldReturnCurrentRoleForExistingToken() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());
        transactionTemplate.executeWithoutResult(status -> {
            var persistedAccount = userAccountRepository.findById(userAccount.getId()).orElseThrow();
            // Prepare a role change without adding a production setter only for this test.
            ReflectionTestUtils.setField(persistedAccount, "role", UserRole.ADMIN);
            userAccountRepository.saveAndFlush(persistedAccount);
        });

        var authenticatedUser = accessTokenService.authenticate(loginResponse.accessToken());

        assertThat(loginResponse.role()).isEqualTo(UserRole.CUSTOMER);
        assertThat(authenticatedUser.role()).isEqualTo(UserRole.ADMIN);
        assertThat(authenticatedUser.accountId()).isEqualTo(userAccount.getId());
        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
    }

    @Test
    void authenticate_WhenAccountIsDeleted_ShouldRejectItsTokenAndKeepOtherAccountTokenValid() {
        var deletedAccount = persistAccount();
        var remainingAccount = persistAccount();
        var deletedAccountLoginResponse = accessTokenService.generateLoginToken(deletedAccount);
        var remainingAccountLoginResponse = accessTokenService.generateLoginToken(remainingAccount);
        var deletedAccountToken = readAndTrackToken(deletedAccountLoginResponse.accessToken());
        var remainingAccountToken = readAndTrackToken(remainingAccountLoginResponse.accessToken());
        userAccountRepository.deleteById(deletedAccount.getId());

        assertThatThrownBy(() -> accessTokenService.authenticate(deletedAccountLoginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");
        var authenticatedUser = accessTokenService.authenticate(remainingAccountLoginResponse.accessToken());

        assertThat(authenticatedUser.accountId()).isEqualTo(remainingAccount.getId());
        assertTokenDidNotChange(remainingAccountToken, remainingAccount.getId());
        transactionTemplate.executeWithoutResult(status -> {
            assertThat(accessTokenRepository.findById(deletedAccountToken.getId())).isEmpty();
            assertThat(userAccountRepository.findById(deletedAccount.getId())).isEmpty();
            assertThat(customerRepository.findById(deletedAccount.getCustomerId())).isPresent();
        });
    }

    /*
     * REVOKE TOKEN
     */

    @Test
    void shouldRevokeTokenWithoutDeletingAccountOrCustomer() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());

        accessTokenService.revokeToken(loginResponse.accessToken());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findById(initialAccessToken.getId())).isEmpty();
            assertThat(userAccountRepository.findById(userAccount.getId())).isPresent();
            assertThat(customerRepository.findById(userAccount.getCustomerId())).isPresent();
        });
        assertThatThrownBy(() -> accessTokenService.authenticate(loginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class);
    }

    @Test
    void shouldRevokeOnlyCurrentTokenAndKeepAnotherTokenOfSameAccountValid() {
        var userAccount = persistAccount();
        var currentLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var otherLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var currentAccessToken = readAndTrackToken(currentLoginResponse.accessToken());
        var otherAccessToken = readAndTrackToken(otherLoginResponse.accessToken());

        accessTokenService.revokeToken(currentLoginResponse.accessToken());

        assertThat(accessTokenRepository.findById(currentAccessToken.getId())).isEmpty();
        assertTokenDidNotChange(otherAccessToken, userAccount.getId());
        assertThat(accessTokenService.authenticate(otherLoginResponse.accessToken()).accountId())
                .isEqualTo(userAccount.getId());
    }

    @Test
    void shouldKeepAnotherAccountsTokenValidAfterRevocation() {
        var currentAccount = persistAccount();
        var otherAccount = persistAccount();
        var currentLoginResponse = accessTokenService.generateLoginToken(currentAccount);
        var otherLoginResponse = accessTokenService.generateLoginToken(otherAccount);
        readAndTrackToken(currentLoginResponse.accessToken());
        var otherAccessToken = readAndTrackToken(otherLoginResponse.accessToken());

        accessTokenService.revokeToken(currentLoginResponse.accessToken());

        assertTokenDidNotChange(otherAccessToken, otherAccount.getId());
        assertThat(accessTokenService.authenticate(otherLoginResponse.accessToken()).accountId())
                .isEqualTo(otherAccount.getId());
    }

    @Test
    void shouldAllowRepeatedRevocationWithoutAffectingOtherTokens() {
        var userAccount = persistAccount();
        var currentLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var otherLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var currentAccessToken = readAndTrackToken(currentLoginResponse.accessToken());
        var otherAccessToken = readAndTrackToken(otherLoginResponse.accessToken());

        accessTokenService.revokeToken(currentLoginResponse.accessToken());
        accessTokenService.revokeToken(currentLoginResponse.accessToken());

        assertThat(accessTokenRepository.findById(currentAccessToken.getId())).isEmpty();
        assertTokenDidNotChange(otherAccessToken, userAccount.getId());
    }

    @Test
    void shouldIgnoreUnknownTokenWithoutChangingExistingToken() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());

        accessTokenService.revokeToken("unknown-access-token");

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
        assertThat(accessTokenService.authenticate(loginResponse.accessToken()).accountId())
                .isEqualTo(userAccount.getId());
    }

    @Test
    void shouldRestoreRevokedTokenWhenCallerTransactionRollsBack() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(transactionStatus -> {
            accessTokenService.revokeToken(loginResponse.accessToken());
            assertThat(accessTokenRepository.findByTokenHash(initialAccessToken.getTokenHash())).isEmpty();
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
        assertThat(accessTokenService.authenticate(loginResponse.accessToken()).accountId())
                .isEqualTo(userAccount.getId());
    }

    /*
     * REVOKE ALL TOKENS
     */

    @Test
    void shouldRevokeEveryTokenOfAccountWithoutDeletingAccountOrCustomer() {
        var userAccount = persistAccount();
        var firstLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var secondLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var firstAccessToken = readAndTrackToken(firstLoginResponse.accessToken());
        var secondAccessToken = readAndTrackToken(secondLoginResponse.accessToken());

        accessTokenService.revokeAllTokens(userAccount.getId());

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            assertThat(accessTokenRepository.findById(firstAccessToken.getId())).isEmpty();
            assertThat(accessTokenRepository.findById(secondAccessToken.getId())).isEmpty();
            assertThat(userAccountRepository.findById(userAccount.getId())).isPresent();
            assertThat(customerRepository.findById(userAccount.getCustomerId())).isPresent();
        });
        assertThatThrownBy(() -> accessTokenService.authenticate(firstLoginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class);
        assertThatThrownBy(() -> accessTokenService.authenticate(secondLoginResponse.accessToken()))
                .isInstanceOf(InvalidAccessTokenException.class);
    }

    @Test
    void shouldKeepAnotherAccountsTokenUnchangedWhenRevokingAllTokens() {
        var currentAccount = persistAccount();
        var otherAccount = persistAccount();
        var currentLoginResponse = accessTokenService.generateLoginToken(currentAccount);
        var otherLoginResponse = accessTokenService.generateLoginToken(otherAccount);
        var currentAccessToken = readAndTrackToken(currentLoginResponse.accessToken());
        var otherAccessToken = readAndTrackToken(otherLoginResponse.accessToken());

        accessTokenService.revokeAllTokens(currentAccount.getId());

        assertThat(accessTokenRepository.findById(currentAccessToken.getId())).isEmpty();
        assertTokenDidNotChange(otherAccessToken, otherAccount.getId());
        assertThat(accessTokenService.authenticate(otherLoginResponse.accessToken()).accountId())
                .isEqualTo(otherAccount.getId());
    }

    @Test
    void shouldRevokeExpiredTokensAsWellAsActiveTokensOfAccount() {
        var userAccount = persistAccount();
        var expiredLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var expiredAccessToken = readAndTrackToken(expiredLoginResponse.accessToken());
        when(clock.instant()).thenReturn(FIXED_TIME.plus(Duration.ofHours(1)));
        var activeLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var activeAccessToken = readAndTrackToken(activeLoginResponse.accessToken());

        accessTokenService.revokeAllTokens(userAccount.getId());

        assertThat(accessTokenRepository.findById(expiredAccessToken.getId())).isEmpty();
        assertThat(accessTokenRepository.findById(activeAccessToken.getId())).isEmpty();
    }

    @Test
    void shouldAllowRevokingAllTokensAgainWithoutAffectingOtherAccounts() {
        var currentAccount = persistAccount();
        var otherAccount = persistAccount();
        var currentLoginResponse = accessTokenService.generateLoginToken(currentAccount);
        var otherLoginResponse = accessTokenService.generateLoginToken(otherAccount);
        readAndTrackToken(currentLoginResponse.accessToken());
        var otherAccessToken = readAndTrackToken(otherLoginResponse.accessToken());

        accessTokenService.revokeAllTokens(currentAccount.getId());
        accessTokenService.revokeAllTokens(currentAccount.getId());

        assertTokenDidNotChange(otherAccessToken, otherAccount.getId());
        assertThat(accessTokenService.authenticate(otherLoginResponse.accessToken()).accountId())
                .isEqualTo(otherAccount.getId());
    }

    @Test
    void shouldIgnoreUnknownAccountWithoutChangingExistingTokens() {
        var userAccount = persistAccount();
        var loginResponse = accessTokenService.generateLoginToken(userAccount);
        var initialAccessToken = readAndTrackToken(loginResponse.accessToken());

        accessTokenService.revokeAllTokens(UUID.randomUUID());

        assertTokenDidNotChange(initialAccessToken, userAccount.getId());
    }

    @Test
    void shouldRestoreEveryTokenWhenRevokeAllCallerTransactionRollsBack() {
        var userAccount = persistAccount();
        var firstLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var secondLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var firstAccessToken = readAndTrackToken(firstLoginResponse.accessToken());
        var secondAccessToken = readAndTrackToken(secondLoginResponse.accessToken());

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(transactionStatus -> {
            accessTokenService.revokeAllTokens(userAccount.getId());
            assertThat(accessTokenRepository.findByTokenHash(firstAccessToken.getTokenHash())).isEmpty();
            assertThat(accessTokenRepository.findByTokenHash(secondAccessToken.getTokenHash())).isEmpty();
            throw new IllegalStateException("Caller transaction failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller transaction failed.");

        assertTokenDidNotChange(firstAccessToken, userAccount.getId());
        assertTokenDidNotChange(secondAccessToken, userAccount.getId());
        assertThat(accessTokenService.authenticate(firstLoginResponse.accessToken()).accountId())
                .isEqualTo(userAccount.getId());
        assertThat(accessTokenService.authenticate(secondLoginResponse.accessToken()).accountId())
                .isEqualTo(userAccount.getId());
    }

    private AccessTokenEntity readAndTrackToken(String rawToken) {
        String tokenHash = calculateSha256Hash(rawToken);
        return transactionTemplate.execute(status -> {
            var persistedAccessToken = accessTokenRepository.findByTokenHash(tokenHash).orElseThrow();
            tokenIds.add(persistedAccessToken.getId());
            return persistedAccessToken;
        });
    }

    private void assertTokenDidNotChange(AccessTokenEntity initialAccessToken, UUID expectedAccountId) {
        transactionTemplate.executeWithoutResult(status -> {
            var persistedAccessToken = accessTokenRepository.findById(initialAccessToken.getId()).orElseThrow();
            assertThat(persistedAccessToken.getTokenHash()).isEqualTo(initialAccessToken.getTokenHash());
            assertThat(persistedAccessToken.getExpiresAt()).isEqualTo(initialAccessToken.getExpiresAt());
            assertThat(persistedAccessToken.getCreatedAt()).isEqualTo(initialAccessToken.getCreatedAt());
            assertThat(persistedAccessToken.getAccount().getId()).isEqualTo(expectedAccountId);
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
