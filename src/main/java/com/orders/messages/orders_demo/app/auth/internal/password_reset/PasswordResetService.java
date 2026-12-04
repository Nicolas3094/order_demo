package com.orders.messages.orders_demo.app.auth.internal.password_reset;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenService;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordChangeException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidPasswordResetTokenException;
import com.orders.messages.orders_demo.app.auth.internal.mail.PasswordResetRequested;

@Service
public class PasswordResetService {
    private static final Duration TOKEN_LIFETIME = Duration.ofMinutes(15);
    private final SecureRandom secureRandom = new SecureRandom();
    private final UserAccountRepository userAccountRepository;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final AccessTokenService accessTokenService;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    public PasswordResetService(UserAccountRepository userAccountRepository,
            PasswordResetTokenRepository passwordResetTokenRepository, PasswordEncoder passwordEncoder,
            AccessTokenService accessTokenService, ApplicationEventPublisher eventPublisher, Clock clock) {
        this.userAccountRepository = userAccountRepository;
        this.passwordResetTokenRepository = passwordResetTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.accessTokenService = accessTokenService;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
    }

    /** Unknown emails receive the same HTTP response without creating a token. */
    @Transactional
    public void requestPasswordReset(String email) {
        var accountByEmail = userAccountRepository.findByEmail(email);
        if (accountByEmail.isEmpty()) {
            return;
        }
        var account = userAccountRepository.findByIdForUpdate(accountByEmail.get().getId());
        if (account.isEmpty()) {
            return;
        }

        String rawToken = generateToken();
        Instant expiresAt = clock.instant().plus(TOKEN_LIFETIME);
        passwordResetTokenRepository.save(PasswordResetTokenEntity.builder()
                .account(account.get()).tokenHash(hashToken(rawToken)).expiresAt(expiresAt).build());
        eventPublisher.publishEvent(new PasswordResetRequested(account.get().getEmail(), rawToken, expiresAt));
    }

    /** Consumes recovery links, changes the password, and closes sessions atomically. */
    @Transactional
    public void resetPassword(ResetPasswordRequest resetPasswordRequest) {
        String rawToken = resetPasswordRequest.token();
        if (Objects.isNull(rawToken) || rawToken.isBlank()) {
            throw new InvalidPasswordResetTokenException();
        }
        String tokenHash = hashToken(rawToken);
        var initialResetToken = passwordResetTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(InvalidPasswordResetTokenException::new);
        var account = userAccountRepository.findByIdForUpdate(initialResetToken.getAccount().getId())
                .orElseThrow(InvalidPasswordResetTokenException::new);

        // Another reset may have consumed this link while this transaction waited for the account lock.
        var resetToken = passwordResetTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(InvalidPasswordResetTokenException::new);
        if (!clock.instant().isBefore(resetToken.getExpiresAt())) {
            throw new InvalidPasswordResetTokenException();
        }
        if (passwordEncoder.matches(resetPasswordRequest.newPassword(), account.getPasswordHash())) {
            throw new InvalidPasswordChangeException();
        }

        account.changePasswordHash(passwordEncoder.encode(resetPasswordRequest.newPassword()));
        userAccountRepository.save(account);
        passwordResetTokenRepository.deleteAllByAccountId(account.getId());
        accessTokenService.revokeAllTokens(account.getId());
    }

    private String generateToken() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private String hashToken(String rawToken) {
        try {
            byte[] tokenHashBytes = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(tokenHashBytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }
}
