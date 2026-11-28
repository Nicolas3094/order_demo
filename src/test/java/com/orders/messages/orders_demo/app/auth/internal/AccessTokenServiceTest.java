package com.orders.messages.orders_demo.app.auth.internal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AccessTokenServiceTest {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");

    @Mock
    private AccessTokenRepository accessTokenRepository;

    private AccessTokenService accessTokenService;

    @BeforeEach
    void setUp() {
        Clock fixedClock = Clock.fixed(FIXED_TIME, ZoneOffset.UTC);
        accessTokenService = new AccessTokenService(accessTokenRepository, fixedClock);
    }

    @Test
    void generateLoginToken_WhenAccountIsProvided_ShouldReturnRawBearerTokenAndPublicAccountData() {
        var userAccount = createUserAccount();

        var loginResponse = accessTokenService.generateLoginToken(userAccount);

        assertThat(loginResponse.accountId()).isEqualTo(userAccount.getId());
        assertThat(loginResponse.email()).isEqualTo(userAccount.getEmail());
        assertThat(loginResponse.role()).isEqualTo(userAccount.getRole());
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

    private UserAccountEntity createUserAccount() {
        return UserAccountEntity.builder()
                .id(UUID.randomUUID())
                .customerId(UUID.randomUUID())
                .email("account@example.com")
                .passwordHash("encoded-password-hash")
                .role(UserRole.ADMIN)
                .build();
    }

    private String calculateSha256Hash(String rawToken) throws NoSuchAlgorithmException {
        byte[] tokenBytes = rawToken.getBytes(StandardCharsets.UTF_8);
        byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256").digest(tokenBytes);
        return HexFormat.of().formatHex(tokenHashBytes);
    }
}
