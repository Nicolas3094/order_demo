package com.orders.messages.orders_demo.app.auth.internal.password_reset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordChangeException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordResetTokenException;
import com.orders.messages.orders_demo.app.auth.internal.mail.PasswordResetRequested;

@ExtendWith(MockitoExtension.class)
class PasswordResetServiceTest {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String RAW_TOKEN = "a".repeat(43);
    private static final String NEW_PASSWORD = "new-secure-password";

    @Mock
    private UserAccountRepository userAccountRepository;
    @Mock
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private AccessTokenService accessTokenService;
    @Mock
    private ApplicationEventPublisher eventPublisher;

    private PasswordResetService passwordResetService;
    private UserAccountEntity userAccount;
    private String tokenHash;

    @BeforeEach
    void setUp() throws Exception {
        passwordResetService = new PasswordResetService(userAccountRepository, passwordResetTokenRepository,
                passwordEncoder, accessTokenService, eventPublisher, Clock.fixed(FIXED_TIME, ZoneOffset.UTC));
        userAccount = UserAccountEntity.builder().id(UUID.randomUUID()).customerId(UUID.randomUUID())
                .email("account@example.com").passwordHash("old-password-hash").build();
        tokenHash = calculateSha256Hash(RAW_TOKEN);
    }

    /*
     * Request password reset
     */

    @Test
    void requestPasswordReset_WhenEmailExists_ShouldStoreOnlyHashAndPublishEmailWithFifteenMinuteToken()
            throws Exception {
        when(userAccountRepository.findByEmail(userAccount.getEmail())).thenReturn(Optional.of(userAccount));
        when(userAccountRepository.findByIdForUpdate(userAccount.getId())).thenReturn(Optional.of(userAccount));

        passwordResetService.requestPasswordReset(userAccount.getEmail());

        var resetTokenCaptor = ArgumentCaptor.forClass(PasswordResetTokenEntity.class);
        var emailEventCaptor = ArgumentCaptor.forClass(PasswordResetRequested.class);
        verify(passwordResetTokenRepository).save(resetTokenCaptor.capture());
        verify(eventPublisher).publishEvent(emailEventCaptor.capture());
        var savedResetToken = resetTokenCaptor.getValue();
        var passwordResetEmail = emailEventCaptor.getValue();
        assertThat(passwordResetEmail.email()).isEqualTo(userAccount.getEmail());
        assertThat(passwordResetEmail.rawToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(Base64.getUrlDecoder().decode(passwordResetEmail.rawToken())).hasSize(32);
        assertThat(savedResetToken.getTokenHash()).isEqualTo(calculateSha256Hash(passwordResetEmail.rawToken()));
        assertThat(savedResetToken.getTokenHash()).isNotEqualTo(passwordResetEmail.rawToken());
        assertThat(savedResetToken.getAccount()).isSameAs(userAccount);
        assertThat(savedResetToken.getExpiresAt()).isEqualTo(FIXED_TIME.plus(Duration.ofMinutes(15)));
        assertThat(passwordResetEmail.expiresAt()).isEqualTo(savedResetToken.getExpiresAt());
        verifyNoInteractions(passwordEncoder, accessTokenService);
    }

    @Test
    void requestPasswordReset_WhenEmailDoesNotExist_ShouldDoNothing() {
        when(userAccountRepository.findByEmail("unknown@example.com")).thenReturn(Optional.empty());

        passwordResetService.requestPasswordReset("unknown@example.com");

        verify(userAccountRepository, never()).findByIdForUpdate(any());
        verifyNoInteractions(passwordResetTokenRepository, passwordEncoder, accessTokenService, eventPublisher);
    }

    @Test
    void requestPasswordReset_WhenAccountWasDeletedBeforeLock_ShouldDoNothing() {
        when(userAccountRepository.findByEmail(userAccount.getEmail())).thenReturn(Optional.of(userAccount));
        when(userAccountRepository.findByIdForUpdate(userAccount.getId())).thenReturn(Optional.empty());

        passwordResetService.requestPasswordReset(userAccount.getEmail());

        verifyNoInteractions(passwordResetTokenRepository, passwordEncoder, accessTokenService, eventPublisher);
    }

    @Test
    void requestPasswordReset_WhenCalledTwice_ShouldGenerateDifferentTokens() {
        when(userAccountRepository.findByEmail(userAccount.getEmail())).thenReturn(Optional.of(userAccount));
        when(userAccountRepository.findByIdForUpdate(userAccount.getId())).thenReturn(Optional.of(userAccount));

        passwordResetService.requestPasswordReset(userAccount.getEmail());
        passwordResetService.requestPasswordReset(userAccount.getEmail());

        var emailEventCaptor = ArgumentCaptor.forClass(PasswordResetRequested.class);
        verify(eventPublisher, times(2)).publishEvent(emailEventCaptor.capture());
        assertThat(emailEventCaptor.getAllValues()).extracting(PasswordResetRequested::rawToken)
                .doesNotHaveDuplicates();
    }

    /*
     * Reset password
     */

    @Test
    void resetPassword_WhenTokenIsValid_ShouldSaveNewHashConsumeLinksAndRevokeSessions() {
        prepareResetToken(FIXED_TIME.plusSeconds(60));
        when(passwordEncoder.encode(NEW_PASSWORD)).thenReturn("new-password-hash");

        passwordResetService.resetPassword(new ResetPasswordRequest(RAW_TOKEN, NEW_PASSWORD));

        assertThat(userAccount.getPasswordHash()).isEqualTo("new-password-hash");
        var resetOrder = inOrder(userAccountRepository, passwordResetTokenRepository, accessTokenService);
        resetOrder.verify(passwordResetTokenRepository).findByTokenHash(tokenHash);
        resetOrder.verify(userAccountRepository).findByIdForUpdate(userAccount.getId());
        resetOrder.verify(passwordResetTokenRepository).findByTokenHash(tokenHash);
        resetOrder.verify(userAccountRepository).save(userAccount);
        resetOrder.verify(passwordResetTokenRepository).deleteAllByAccountId(userAccount.getId());
        resetOrder.verify(accessTokenService).revokeAllTokens(userAccount.getId());
        verifyNoInteractions(eventPublisher);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void resetPassword_WhenTokenIsBlank_ShouldRejectWithoutConsultingDatabase(String invalidToken) {
        assertThatThrownBy(
                () -> passwordResetService.resetPassword(new ResetPasswordRequest(invalidToken, NEW_PASSWORD)))
                .isInstanceOf(InvalidPasswordResetTokenException.class)
                .hasMessage("Invalid or expired password reset token.");

        verifyNoInteractions(userAccountRepository, passwordResetTokenRepository, passwordEncoder, accessTokenService);
    }

    @Test
    void resetPassword_WhenTokenDoesNotExist_ShouldRejectWithoutEffects() {
        when(passwordResetTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> passwordResetService.resetPassword(new ResetPasswordRequest(RAW_TOKEN, NEW_PASSWORD)))
                .isInstanceOf(InvalidPasswordResetTokenException.class);

        verifyNoInteractions(userAccountRepository, passwordEncoder, accessTokenService);
    }

    @ParameterizedTest
    @ValueSource(longs = { -1, 0 })
    void resetPassword_WhenTokenHasExpiredOrExpiresNow_ShouldRejectWithoutEffects(long expirationOffset) {
        prepareResetToken(FIXED_TIME.plusSeconds(expirationOffset));

        assertThatThrownBy(() -> passwordResetService.resetPassword(new ResetPasswordRequest(RAW_TOKEN, NEW_PASSWORD)))
                .isInstanceOf(InvalidPasswordResetTokenException.class);

        verifyNoInteractions(passwordEncoder, accessTokenService);
        verify(passwordResetTokenRepository, never()).deleteAllByAccountId(any());
        verify(userAccountRepository, never()).save(any());
    }

    @Test
    void resetPassword_WhenTokenWasConsumedWhileWaitingForLock_ShouldRejectWithoutEffects() {
        var resetToken = createResetToken(FIXED_TIME.plusSeconds(60));
        when(passwordResetTokenRepository.findByTokenHash(tokenHash))
                .thenReturn(Optional.of(resetToken), Optional.empty());
        when(userAccountRepository.findByIdForUpdate(userAccount.getId())).thenReturn(Optional.of(userAccount));

        assertThatThrownBy(() -> passwordResetService.resetPassword(new ResetPasswordRequest(RAW_TOKEN, NEW_PASSWORD)))
                .isInstanceOf(InvalidPasswordResetTokenException.class);

        verifyNoInteractions(passwordEncoder, accessTokenService);
    }

    @Test
    void resetPassword_WhenAccountNoLongerExists_ShouldRejectWithoutEffects() {
        when(passwordResetTokenRepository.findByTokenHash(tokenHash))
                .thenReturn(Optional.of(createResetToken(FIXED_TIME.plusSeconds(60))));
        when(userAccountRepository.findByIdForUpdate(userAccount.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> passwordResetService.resetPassword(new ResetPasswordRequest(RAW_TOKEN, NEW_PASSWORD)))
                .isInstanceOf(InvalidPasswordResetTokenException.class);

        verifyNoInteractions(passwordEncoder, accessTokenService);
    }

    @Test
    void resetPassword_WhenNewPasswordMatchesExistingPassword_ShouldRejectWithoutConsumingToken() {
        prepareResetToken(FIXED_TIME.plusSeconds(60));
        when(passwordEncoder.matches(NEW_PASSWORD, userAccount.getPasswordHash())).thenReturn(true);

        assertThatThrownBy(() -> passwordResetService.resetPassword(new ResetPasswordRequest(RAW_TOKEN, NEW_PASSWORD)))
                .isInstanceOf(InvalidPasswordChangeException.class);

        verify(passwordEncoder, never()).encode(any());
        verify(passwordResetTokenRepository, never()).deleteAllByAccountId(any());
        verifyNoInteractions(accessTokenService);
    }

    private void prepareResetToken(Instant expiresAt) {
        when(passwordResetTokenRepository.findByTokenHash(tokenHash))
                .thenReturn(Optional.of(createResetToken(expiresAt)));
        when(userAccountRepository.findByIdForUpdate(userAccount.getId())).thenReturn(Optional.of(userAccount));
    }

    private PasswordResetTokenEntity createResetToken(Instant expiresAt) {
        return PasswordResetTokenEntity.builder().account(userAccount).tokenHash(tokenHash).expiresAt(expiresAt)
                .build();
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(rawToken.getBytes(StandardCharsets.UTF_8)));
    }
}
