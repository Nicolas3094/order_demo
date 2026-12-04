package com.orders.messages.orders_demo.app.auth.internal.email_verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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

import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidEmailVerificationTokenException;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationRequested;

@ExtendWith(MockitoExtension.class)
class EmailVerificationServiceTest {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String RAW_TOKEN = "a".repeat(43);
    @Mock
    private UserAccountRepository userAccountRepository;
    @Mock
    private EmailVerificationTokenRepository emailVerificationTokenRepository;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    private EmailVerificationService emailVerificationService;
    private UserAccountEntity account;
    private String tokenHash;

    @BeforeEach
    void setUp() throws Exception {
        emailVerificationService = new EmailVerificationService(userAccountRepository,
                emailVerificationTokenRepository, eventPublisher, Clock.fixed(FIXED_TIME, ZoneOffset.UTC));
        account = UserAccountEntity.builder().id(UUID.randomUUID()).customerId(UUID.randomUUID())
                .email("account@example.com").passwordHash("password-hash").build();
        tokenHash = calculateSha256Hash(RAW_TOKEN);
    }

    @Test
    void sendVerification_WhenAccountIsUnverified_ShouldStoreHashAndPublishTwentyFourHourLink() throws Exception {
        emailVerificationService.sendVerification(account);

        var verificationTokenCaptor = ArgumentCaptor.forClass(EmailVerificationTokenEntity.class);
        var emailEventCaptor = ArgumentCaptor.forClass(EmailVerificationRequested.class);
        verify(emailVerificationTokenRepository).save(verificationTokenCaptor.capture());
        verify(eventPublisher).publishEvent(emailEventCaptor.capture());
        var verificationToken = verificationTokenCaptor.getValue();
        var emailEvent = emailEventCaptor.getValue();
        assertThat(emailEvent.rawToken()).matches("[A-Za-z0-9_-]{43}");
        assertThat(emailEvent.email()).isEqualTo(account.getEmail());
        assertThat(verificationToken.getTokenHash()).isEqualTo(calculateSha256Hash(emailEvent.rawToken()));
        assertThat(verificationToken.getTokenHash()).isNotEqualTo(emailEvent.rawToken());
        assertThat(verificationToken.getExpiresAt()).isEqualTo(FIXED_TIME.plus(Duration.ofHours(24)));
        assertThat(emailEvent.expiresAt()).isEqualTo(verificationToken.getExpiresAt());
        assertThat(verificationToken.getAccount()).isSameAs(account);
        assertThat(account.isEmailVerified()).isFalse();
    }

    @Test
    void sendVerification_WhenAccountIsAlreadyVerified_ShouldDoNothing() {
        account.verifyEmail();

        emailVerificationService.sendVerification(account);

        verifyNoInteractions(emailVerificationTokenRepository, eventPublisher);
    }

    @Test
    void resendVerification_WhenAccountExists_ShouldSendToStoredEmail() {
        when(userAccountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.of(account));

        emailVerificationService.resendVerification(account.getId());

        var emailEventCaptor = ArgumentCaptor.forClass(EmailVerificationRequested.class);
        verify(eventPublisher).publishEvent(emailEventCaptor.capture());
        assertThat(emailEventCaptor.getValue().email()).isEqualTo(account.getEmail());
    }

    @Test
    void resendVerification_WhenAccountDoesNotExist_ShouldRejectWithoutSendingEmail() {
        when(userAccountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> emailVerificationService.resendVerification(account.getId()))
                .isInstanceOf(InvalidCredentialsException.class);

        verifyNoInteractions(emailVerificationTokenRepository, eventPublisher);
    }

    @Test
    void resendVerification_WhenAccountIsVerified_ShouldNotCreateAnotherToken() {
        account.verifyEmail();
        when(userAccountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.of(account));

        emailVerificationService.resendVerification(account.getId());

        verifyNoInteractions(emailVerificationTokenRepository, eventPublisher);
    }

    @Test
    void verifyEmail_WhenTokenIsValid_ShouldConfirmAccountAndConsumeAllItsLinks() {
        prepareVerificationToken(FIXED_TIME.plusSeconds(60));

        emailVerificationService.verifyEmail(RAW_TOKEN);

        assertThat(account.isEmailVerified()).isTrue();
        assertThat(account.getPasswordHash()).isEqualTo("password-hash");
        verify(userAccountRepository).save(account);
        verify(emailVerificationTokenRepository).deleteAllByAccountId(account.getId());
        verifyNoInteractions(eventPublisher);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void verifyEmail_WhenTokenIsBlank_ShouldRejectBeforeConsultingDatabase(String invalidToken) {
        assertThatThrownBy(() -> emailVerificationService.verifyEmail(invalidToken))
                .isInstanceOf(InvalidEmailVerificationTokenException.class)
                .hasMessage("Invalid or expired email verification token.");

        verifyNoInteractions(userAccountRepository, emailVerificationTokenRepository, eventPublisher);
    }

    @Test
    void verifyEmail_WhenTokenDoesNotExist_ShouldRejectWithoutChangingAccount() {
        when(emailVerificationTokenRepository.findByTokenHash(tokenHash)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> emailVerificationService.verifyEmail(RAW_TOKEN))
                .isInstanceOf(InvalidEmailVerificationTokenException.class);

        verifyNoInteractions(userAccountRepository, eventPublisher);
    }

    @ParameterizedTest
    @ValueSource(longs = { -1, 0 })
    void verifyEmail_WhenTokenExpiredOrExpiresNow_ShouldRejectWithoutConsumingLink(long expirationOffset) {
        prepareVerificationToken(FIXED_TIME.plusSeconds(expirationOffset));

        assertThatThrownBy(() -> emailVerificationService.verifyEmail(RAW_TOKEN))
                .isInstanceOf(InvalidEmailVerificationTokenException.class);

        assertThat(account.isEmailVerified()).isFalse();
        verify(userAccountRepository, never()).save(any());
        verify(emailVerificationTokenRepository, never()).deleteAllByAccountId(any());
    }

    @Test
    void verifyEmail_WhenAccountWasDeleted_ShouldRejectWithoutConsumingLink() {
        when(emailVerificationTokenRepository.findByTokenHash(tokenHash))
                .thenReturn(Optional.of(createToken(FIXED_TIME.plusSeconds(60))));
        when(userAccountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> emailVerificationService.verifyEmail(RAW_TOKEN))
                .isInstanceOf(InvalidEmailVerificationTokenException.class);

        verify(emailVerificationTokenRepository, never()).deleteAllByAccountId(any());
    }

    @Test
    void verifyEmail_WhenAnotherRequestConsumedTokenWhileWaitingForLock_ShouldReject() {
        when(emailVerificationTokenRepository.findByTokenHash(tokenHash))
                .thenReturn(Optional.of(createToken(FIXED_TIME.plusSeconds(60))), Optional.empty());
        when(userAccountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.of(account));

        assertThatThrownBy(() -> emailVerificationService.verifyEmail(RAW_TOKEN))
                .isInstanceOf(InvalidEmailVerificationTokenException.class);

        assertThat(account.isEmailVerified()).isFalse();
        verify(userAccountRepository, never()).save(any());
    }

    private void prepareVerificationToken(Instant expiresAt) {
        when(emailVerificationTokenRepository.findByTokenHash(tokenHash))
                .thenReturn(Optional.of(createToken(expiresAt)));
        when(userAccountRepository.findByIdForUpdate(account.getId())).thenReturn(Optional.of(account));
    }

    private EmailVerificationTokenEntity createToken(Instant expiresAt) {
        return EmailVerificationTokenEntity.builder().account(account).tokenHash(tokenHash).expiresAt(expiresAt)
                .build();
    }

    private String calculateSha256Hash(String rawToken) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(rawToken.getBytes(StandardCharsets.UTF_8)));
    }
}
