package com.orders.messages.orders_demo.app.auth.internal.access_token;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidAccessTokenException;
import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.customer.internal.exceptions.CustomerNotFoundException;

@ExtendWith(MockitoExtension.class)
class AccessTokenServiceTest {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");

    private static final String RAW_TOKEN = "a".repeat(43);

    @Mock
    private AccessTokenRepository accessTokenRepository;
    @Mock
    private CustomerInternalApi customerInternalApi;

    private AccessTokenService accessTokenService;
    private String tokenHash;

    @BeforeEach
    void setUp() throws NoSuchAlgorithmException {
        Clock fixedClock = Clock.fixed(FIXED_TIME, ZoneOffset.UTC);
        accessTokenService = new AccessTokenService(accessTokenRepository, fixedClock, customerInternalApi);
        tokenHash = calculateSha256Hash(RAW_TOKEN);
    }

    @Test
    void generateLoginToken_WhenAccountIsProvided_ShouldReturnRawBearerTokenAndPublicAccountData() {
        var userAccount = createUserAccount();

        var loginResponse = accessTokenService.generateLoginToken(userAccount);

        assertThat(loginResponse.customerId()).isEqualTo(userAccount.getCustomerId());
        assertThat(loginResponse.email()).isEqualTo(userAccount.getEmail());
        assertThat(loginResponse.role()).isEqualTo(userAccount.getRole());
        assertThat(loginResponse.emailVerified()).isEqualTo(userAccount.isEmailVerified());
        assertThat(loginResponse.tokenType()).isEqualTo("Bearer");
        assertThat(loginResponse.accessToken()).isNotBlank();
    }

    @Test
    void generateLoginToken_WhenTokenIsGenerated_ShouldReturnUrlSafeTokenWith256Bits() {
        var userAccount = createUserAccount();

        var loginResponse = accessTokenService.generateLoginToken(userAccount);

        assertThat(loginResponse.accessToken()).matches("[A-Za-z0-9_-]{43}");
        byte[] decodedTokenBytes = Base64.getUrlDecoder().decode(loginResponse.accessToken());
        assertThat(decodedTokenBytes).hasSize(32);
    }

    @Test
    void generateLoginToken_WhenTokenIsSaved_ShouldPersistOnlySha256HashOfReturnedToken()
            throws NoSuchAlgorithmException {
        var userAccount = createUserAccount();

        var loginResponse = accessTokenService.generateLoginToken(userAccount);

        var accessTokenCaptor = ArgumentCaptor.forClass(AccessTokenEntity.class);
        verify(accessTokenRepository).save(accessTokenCaptor.capture());
        String persistedTokenHash = accessTokenCaptor.getValue().getTokenHash();
        String expectedTokenHash = calculateSha256Hash(loginResponse.accessToken());
        assertThat(persistedTokenHash).matches("[0-9a-f]{64}");
        assertThat(persistedTokenHash).isEqualTo(expectedTokenHash);
        assertThat(persistedTokenHash).isNotEqualTo(loginResponse.accessToken());
    }

    @Test
    void generateLoginToken_WhenTokenIsSaved_ShouldAssociateProvidedAccount() {
        var userAccount = createUserAccount();

        accessTokenService.generateLoginToken(userAccount);

        var accessTokenCaptor = ArgumentCaptor.forClass(AccessTokenEntity.class);
        verify(accessTokenRepository).save(accessTokenCaptor.capture());
        assertThat(accessTokenCaptor.getValue().getAccount()).isSameAs(userAccount);
    }

    @Test
    void generateLoginToken_WhenClockIsFixed_ShouldUseSameThirtyMinuteExpirationInEntityAndResponse() {
        var userAccount = createUserAccount();
        Instant expectedExpiration = FIXED_TIME.plus(Duration.ofMinutes(30));

        var loginResponse = accessTokenService.generateLoginToken(userAccount);

        var accessTokenCaptor = ArgumentCaptor.forClass(AccessTokenEntity.class);
        verify(accessTokenRepository).save(accessTokenCaptor.capture());
        assertThat(loginResponse.expiresAt()).isEqualTo(expectedExpiration);
        assertThat(accessTokenCaptor.getValue().getExpiresAt()).isEqualTo(expectedExpiration);
    }

    @Test
    void generateLoginToken_WhenCalledTwice_ShouldGenerateDifferentTokensAndHashes() {
        var userAccount = createUserAccount();

        var firstLoginResponse = accessTokenService.generateLoginToken(userAccount);
        var secondLoginResponse = accessTokenService.generateLoginToken(userAccount);

        var accessTokenCaptor = ArgumentCaptor.forClass(AccessTokenEntity.class);
        verify(accessTokenRepository, times(2)).save(accessTokenCaptor.capture());
        var savedAccessTokens = accessTokenCaptor.getAllValues();
        assertThat(firstLoginResponse.accessToken()).isNotEqualTo(secondLoginResponse.accessToken());
        assertThat(savedAccessTokens).extracting(AccessTokenEntity::getTokenHash).doesNotHaveDuplicates();
    }

    @Test
    void generateLoginToken_WhenRepositorySaveFails_ShouldPropagateOriginalFailure() {
        var userAccount = createUserAccount();
        var tokenSaveFailure = new IllegalStateException("Token could not be saved.");
        when(accessTokenRepository.save(any(AccessTokenEntity.class))).thenThrow(tokenSaveFailure);

        assertThatThrownBy(() -> accessTokenService.generateLoginToken(userAccount)).isSameAs(tokenSaveFailure);

        verify(accessTokenRepository).save(any(AccessTokenEntity.class));
    }

    /*
     * AUTHENTICATE
     */

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void authenticate_WhenTokenIsValid_ShouldReturnCurrentAccountIdentity(UserRole userRole) {
        var userAccount = createUserAccount(userRole);
        var accessToken = createAccessToken(userAccount, FIXED_TIME.plusSeconds(60));
        var activeCustomer = createCustomerResponse(userAccount, CustomerStatus.ACTIVE);
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(accessToken));
        when(customerInternalApi.getCustomer(userAccount.getCustomerId())).thenReturn(activeCustomer);

        var authenticatedUser = accessTokenService.authenticate(RAW_TOKEN);

        assertThat(authenticatedUser.accountId()).isEqualTo(userAccount.getId());
        assertThat(authenticatedUser.customerId()).isEqualTo(userAccount.getCustomerId());
        assertThat(authenticatedUser.email()).isEqualTo(userAccount.getEmail());
        assertThat(authenticatedUser.role()).isEqualTo(userRole);
        assertThat(authenticatedUser.emailVerified()).isEqualTo(userAccount.isEmailVerified());
        verify(accessTokenRepository).findByTokenHash(tokenHash);
        verify(customerInternalApi).getCustomer(userAccount.getCustomerId());
        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void authenticate_WhenTokenIsNullOrBlank_ShouldRejectBeforeConsultingRepositories(String invalidToken) {
        assertThatThrownBy(() -> accessTokenService.authenticate(invalidToken))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        verifyNoInteractions(accessTokenRepository, customerInternalApi);
    }

    @Test
    void authenticate_WhenTokenHashDoesNotExist_ShouldRejectWithoutConsultingCustomer() {
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> accessTokenService.authenticate(RAW_TOKEN))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        verify(accessTokenRepository).findByTokenHash(tokenHash);
        verifyNoInteractions(customerInternalApi);
        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    @ParameterizedTest
    @ValueSource(longs = { -1, 0 })
    void authenticate_WhenTokenHasExpiredOrExpiresExactlyNow_ShouldRejectWithoutConsultingCustomer(
            long expirationOffsetInSeconds) {
        var userAccount = createUserAccount();
        Instant expirationTime = FIXED_TIME.plusSeconds(expirationOffsetInSeconds);
        var accessToken = createAccessToken(userAccount, expirationTime);
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(accessToken));

        assertThatThrownBy(() -> accessTokenService.authenticate(RAW_TOKEN))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        verifyNoInteractions(customerInternalApi);
        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    @Test
    void authenticate_WhenTokenExpiresOneNanosecondLater_ShouldAcceptWithoutExtendingExpiration() {
        var userAccount = createUserAccount();
        Instant expirationTime = FIXED_TIME.plusNanos(1);
        var accessToken = createAccessToken(userAccount, expirationTime);
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(accessToken));
        when(customerInternalApi.getCustomer(userAccount.getCustomerId()))
                .thenReturn(createCustomerResponse(userAccount, CustomerStatus.ACTIVE));

        var authenticatedUser = accessTokenService.authenticate(RAW_TOKEN);

        assertThat(authenticatedUser.accountId()).isEqualTo(userAccount.getId());
        assertThat(accessToken.getExpiresAt()).isEqualTo(expirationTime);
        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    @Test
    void authenticate_WhenAssociatedCustomerDoesNotExist_ShouldTranslateToInvalidAccessToken() {
        var userAccount = createUserAccount();
        var accessToken = createAccessToken(userAccount, FIXED_TIME.plusSeconds(60));
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(accessToken));
        when(customerInternalApi.getCustomer(userAccount.getCustomerId())).thenThrow(new CustomerNotFoundException());

        assertThatThrownBy(() -> accessTokenService.authenticate(RAW_TOKEN))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        verify(customerInternalApi).getCustomer(userAccount.getCustomerId());
        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    @Test
    void authenticate_WhenCustomerIsBlocked_ShouldRejectWithoutChangingToken() {
        var userAccount = createUserAccount();
        Instant expirationTime = FIXED_TIME.plusSeconds(60);
        var accessToken = createAccessToken(userAccount, expirationTime);
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(accessToken));
        when(customerInternalApi.getCustomer(userAccount.getCustomerId()))
                .thenReturn(createCustomerResponse(userAccount, CustomerStatus.BLOCKED));

        assertThatThrownBy(() -> accessTokenService.authenticate(RAW_TOKEN))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        assertThat(accessToken.getTokenHash()).isEqualTo(tokenHash);
        assertThat(accessToken.getExpiresAt()).isEqualTo(expirationTime);
        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    @Test
    void authenticate_WhenTokenLookupFailsUnexpectedly_ShouldPropagateOriginalFailure() {
        var tokenLookupFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenThrow(tokenLookupFailure);

        assertThatThrownBy(() -> accessTokenService.authenticate(RAW_TOKEN)).isSameAs(tokenLookupFailure);

        verifyNoInteractions(customerInternalApi);
    }

    @Test
    void authenticate_WhenCustomerLookupFailsUnexpectedly_ShouldPropagateOriginalFailure() {
        var userAccount = createUserAccount();
        var accessToken = createAccessToken(userAccount, FIXED_TIME.plusSeconds(60));
        var customerLookupFailure = new DataAccessResourceFailureException("Customer database is unavailable.");
        when(accessTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.of(accessToken));
        when(customerInternalApi.getCustomer(userAccount.getCustomerId())).thenThrow(customerLookupFailure);

        assertThatThrownBy(() -> accessTokenService.authenticate(RAW_TOKEN)).isSameAs(customerLookupFailure);

        verify(accessTokenRepository, never()).save(any(AccessTokenEntity.class));
    }

    /*
     * REVOKE TOKEN
     */

    @Test
    void revokeToken_WhenRawTokenIsProvided_ShouldDeleteOnlyByItsHash() {
        accessTokenService.revokeToken(RAW_TOKEN);

        verify(accessTokenRepository).deleteByTokenHash(tokenHash);
        verify(accessTokenRepository, never()).deleteByTokenHash(RAW_TOKEN);
        verify(accessTokenRepository, never()).findByTokenHash(any());
        verifyNoInteractions(customerInternalApi);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void revokeToken_WhenTokenIsNullOrBlank_ShouldRejectWithoutConsultingRepository(String invalidToken) {
        assertThatThrownBy(() -> accessTokenService.revokeToken(invalidToken))
                .isInstanceOf(InvalidAccessTokenException.class)
                .hasMessage("Invalid or expired access token.");

        verifyNoInteractions(accessTokenRepository, customerInternalApi);
    }

    @Test
    void revokeToken_WhenDeletionFails_ShouldPropagateOriginalFailure() {
        var tokenDeletionFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        doThrow(tokenDeletionFailure).when(accessTokenRepository).deleteByTokenHash(tokenHash);

        assertThatThrownBy(() -> accessTokenService.revokeToken(RAW_TOKEN)).isSameAs(tokenDeletionFailure);

        verifyNoInteractions(customerInternalApi);
    }

    /*
     * REVOKE ALL TOKENS
     */

    @Test
    void revokeAllTokens_WhenAccountIsProvided_ShouldDeleteOnlyItsTokens() {
        UUID accountId = UUID.randomUUID();

        accessTokenService.revokeAllTokens(accountId);

        verify(accessTokenRepository).deleteAllByAccountId(accountId);
        verifyNoInteractions(customerInternalApi);
    }

    @Test
    void revokeAllTokens_WhenAccountIdIsNull_ShouldRejectWithoutConsultingRepository() {
        assertThatThrownBy(() -> accessTokenService.revokeAllTokens(null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("Account ID must not be null.");

        verifyNoInteractions(accessTokenRepository, customerInternalApi);
    }

    @Test
    void revokeAllTokens_WhenDeletionFails_ShouldPropagateOriginalFailure() {
        UUID accountId = UUID.randomUUID();
        var tokenDeletionFailure = new DataAccessResourceFailureException("Token database is unavailable.");
        doThrow(tokenDeletionFailure).when(accessTokenRepository).deleteAllByAccountId(accountId);

        assertThatThrownBy(() -> accessTokenService.revokeAllTokens(accountId)).isSameAs(tokenDeletionFailure);

        verifyNoInteractions(customerInternalApi);
    }

    private AccessTokenEntity createAccessToken(UserAccountEntity userAccount, Instant expirationTime) {
        return AccessTokenEntity.builder().account(userAccount).tokenHash(tokenHash).expiresAt(expirationTime).build();
    }

    private CustomerResponse createCustomerResponse(UserAccountEntity userAccount, CustomerStatus customerStatus) {
        return CustomerResponse.builder()
                .id(userAccount.getCustomerId())
                .email("contact@example.com")
                .name("Test Customer")
                .status(customerStatus)
                .build();
    }

    private UserAccountEntity createUserAccount() {
        return createUserAccount(UserRole.ADMIN);
    }

    private UserAccountEntity createUserAccount(UserRole userRole) {
        return UserAccountEntity.builder()
                .id(UUID.randomUUID())
                .customerId(UUID.randomUUID())
                .email("account@example.com")
                .passwordHash("encoded-password-hash")
                .role(userRole)
                .build();
    }

    private String calculateSha256Hash(String rawToken) throws NoSuchAlgorithmException {
        byte[] tokenBytes = rawToken.getBytes(StandardCharsets.UTF_8);
        byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256").digest(tokenBytes);
        return HexFormat.of().formatHex(tokenHashBytes);
    }
}
