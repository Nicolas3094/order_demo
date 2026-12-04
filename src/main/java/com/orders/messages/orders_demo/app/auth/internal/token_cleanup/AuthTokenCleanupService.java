package com.orders.messages.orders_demo.app.auth.internal.token_cleanup;

import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;

@Service
public class AuthTokenCleanupService {
    private final AccessTokenRepository accessTokenRepository;
    private final PasswordResetTokenRepository passwordResetTokenRepository;
    private final EmailVerificationTokenRepository emailVerificationTokenRepository;
    private final Clock clock;

    public AuthTokenCleanupService(AccessTokenRepository accessTokenRepository,
            PasswordResetTokenRepository passwordResetTokenRepository,
            EmailVerificationTokenRepository emailVerificationTokenRepository, Clock clock) {
        this.accessTokenRepository = accessTokenRepository;
        this.passwordResetTokenRepository = passwordResetTokenRepository;
        this.emailVerificationTokenRepository = emailVerificationTokenRepository;
        this.clock = clock;
    }

    /** Deletes all expired authentication tokens using one evaluation time and transaction. */
    @Transactional
    public void deleteExpiredTokens() {
        Instant expirationTime = clock.instant();
        accessTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        passwordResetTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
        emailVerificationTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime);
    }
}
