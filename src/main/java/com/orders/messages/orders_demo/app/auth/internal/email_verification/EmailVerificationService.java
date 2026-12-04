package com.orders.messages.orders_demo.app.auth.internal.email_verification;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.auth.internal.UserAccountEntity;
import com.orders.messages.orders_demo.app.auth.internal.UserAccountRepository;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidEmailVerificationTokenException;
import com.orders.messages.orders_demo.app.auth.internal.mail.EmailVerificationRequested;

@Service
public class EmailVerificationService {
    private static final Duration TOKEN_LIFETIME = Duration.ofHours(24);
    private final SecureRandom secureRandom = new SecureRandom();
    private final UserAccountRepository userAccountRepository;
    private final EmailVerificationTokenRepository emailVerificationTokenRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    public EmailVerificationService(UserAccountRepository userAccountRepository,
            EmailVerificationTokenRepository emailVerificationTokenRepository,
            ApplicationEventPublisher eventPublisher, Clock clock) {
        this.userAccountRepository = userAccountRepository;
        this.emailVerificationTokenRepository = emailVerificationTokenRepository;
        this.eventPublisher = eventPublisher;
        this.clock = clock;
    }

    /** The email listener sends only after the account transaction commits. */
    @Transactional
    public void sendVerification(UserAccountEntity account) {
        if (account.isEmailVerified()) {
            return;
        }
        String rawToken = generateToken();
        var expiresAt = clock.instant().plus(TOKEN_LIFETIME);
        emailVerificationTokenRepository.save(EmailVerificationTokenEntity.builder()
                .account(account).tokenHash(hashToken(rawToken)).expiresAt(expiresAt).build());
        eventPublisher.publishEvent(new EmailVerificationRequested(account.getEmail(), rawToken, expiresAt));
    }

    /** Resends only to the authenticated account's stored email. */
    @Transactional
    public void resendVerification(UUID accountId) {
        var account = userAccountRepository.findByIdForUpdate(accountId)
                .orElseThrow(InvalidCredentialsException::new);
        sendVerification(account);
    }

    @Transactional
    public void verifyEmail(String rawToken) {
        if (Objects.isNull(rawToken) || rawToken.isBlank()) {
            throw new InvalidEmailVerificationTokenException();
        }
        String tokenHash = hashToken(rawToken);
        var initialToken = emailVerificationTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(InvalidEmailVerificationTokenException::new);
        var account = userAccountRepository.findByIdForUpdate(initialToken.getAccount().getId())
                .orElseThrow(InvalidEmailVerificationTokenException::new);
        // A concurrent confirmation may consume the token while this transaction waits for the account lock.
        var verificationToken = emailVerificationTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(InvalidEmailVerificationTokenException::new);
        if (!clock.instant().isBefore(verificationToken.getExpiresAt())) {
            throw new InvalidEmailVerificationTokenException();
        }
        account.verifyEmail();
        userAccountRepository.save(account);
        emailVerificationTokenRepository.deleteAllByAccountId(account.getId());
    }

    private String generateToken() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private String hashToken(String rawToken) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }
}
