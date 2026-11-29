package com.orders.messages.orders_demo.app.auth.internal.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.auth.internal.exceptions.AuthRateLimitExceededException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;

/** In-memory authentication limits for a single application instance. */
@Component
public class AuthAttemptLimiter {
    private final ConcurrentHashMap<LoginKey, AttemptWindow> attemptWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<RequestKey, RequestWindow> requestWindows = new ConcurrentHashMap<>();
    private final Clock clock;
    private final AuthRateLimitProperties properties;

    public AuthAttemptLimiter(Clock clock, AuthRateLimitProperties properties) {
        this.clock = clock;
        this.properties = properties;
    }

    /** Reserves a slot before authentication; only credential failures consume it. */
    public <T> T executeLogin(String email, String clientAddress, Supplier<T> loginOperation) {
        Objects.requireNonNull(loginOperation, "Login operation is required.");
        var loginKey = new LoginKey(Objects.requireNonNull(email).strip().toLowerCase(Locale.ROOT),
                Objects.requireNonNull(clientAddress));
        var attemptWindow = reserveAttempt(loginKey);
        try {
            T loginResponse = loginOperation.get();
            completeAttempt(loginKey, attemptWindow, AttemptOutcome.SUCCESS);
            return loginResponse;
        } catch (InvalidCredentialsException exception) {
            completeAttempt(loginKey, attemptWindow, AttemptOutcome.FAILURE);
            throw exception;
        } catch (RuntimeException | Error exception) {
            completeAttempt(loginKey, attemptWindow, AttemptOutcome.UNCOUNTED);
            throw exception;
        }
    }

    public void checkRegistration(String clientAddress) {
        consumeRequest(RequestOperation.REGISTRATION, clientAddress,
                properties.maxRegistrationRequests(), properties.registrationWindow());
    }

    /** Counts known and unknown emails equally; the IP limit also bounds address rotation. */
    public void checkPasswordRecovery(String email, String clientAddress) {
        consumeRequest(RequestOperation.RECOVERY_IP, clientAddress,
                properties.maxRecoveryRequestsPerIp(), properties.recoveryWindow());
        consumeRequest(RequestOperation.RECOVERY_EMAIL, Objects.requireNonNull(email).strip().toLowerCase(Locale.ROOT),
                properties.maxRecoveryRequests(), properties.recoveryWindow());
    }

    public void checkVerificationResend(UUID accountId) {
        consumeRequest(RequestOperation.VERIFICATION_RESEND, Objects.requireNonNull(accountId).toString(),
                properties.maxVerificationResends(), properties.verificationResendWindow());
    }

    public void checkPasswordResetToken(String clientAddress) {
        consumeRequest(RequestOperation.PASSWORD_RESET_TOKEN, clientAddress,
                properties.maxTokenAttempts(), properties.tokenAttemptWindow());
    }

    public void checkEmailVerificationToken(String clientAddress) {
        consumeRequest(RequestOperation.EMAIL_VERIFICATION_TOKEN, clientAddress,
                properties.maxTokenAttempts(), properties.tokenAttemptWindow());
    }

    /** Request budgets remain consumed even when the protected operation fails. */
    private void consumeRequest(RequestOperation operation, String subject, int maximumRequests, Duration duration) {
        var requestKey = new RequestKey(operation, Objects.requireNonNull(subject));
        requestWindows.compute(requestKey, (key, existingWindow) -> {
            Instant now = clock.instant();
            var window = existingWindow;
            if (window == null || !now.isBefore(window.expiresAt())) {
                window = new RequestWindow(0, now.plus(duration));
            }
            if (window.requests() >= maximumRequests) {
                throw new AuthRateLimitExceededException("Too many authentication requests. Try again later.",
                        remainingSeconds(window.expiresAt(), now));
            }
            return new RequestWindow(window.requests() + 1, window.expiresAt());
        });
    }

    @Scheduled(fixedDelayString = "${app.auth.rate-limit.cleanup-interval:60000}",
            initialDelayString = "${app.auth.rate-limit.cleanup-interval:60000}")
    public void removeExpiredWindows() {
        Instant now = clock.instant();
        attemptWindows.keySet().forEach(loginKey -> attemptWindows.computeIfPresent(loginKey,
                (key, window) -> window.isExpired(now) ? null : window));
        requestWindows.keySet().forEach(requestKey -> requestWindows.computeIfPresent(requestKey,
                (key, window) -> !now.isBefore(window.expiresAt()) ? null : window));
    }

    private AttemptWindow reserveAttempt(LoginKey loginKey) {
        return attemptWindows.compute(loginKey, (key, existingWindow) -> {
            Instant now = clock.instant();
            var window = existingWindow;
            if (window == null || window.isExpired(now)) {
                window = new AttemptWindow(now.plus(properties.loginWindow()));
            }
            if (window.isFull(properties.maxLoginFailures())) {
                throw new AuthRateLimitExceededException(retryAfterSeconds(window, now));
            }
            window.startAttempt();
            return window;
        });
    }

    private void completeAttempt(LoginKey loginKey, AttemptWindow reservedWindow, AttemptOutcome outcome) {
        attemptWindows.computeIfPresent(loginKey, (key, currentWindow) -> {
            // An expired request must not modify a replacement window for the same key.
            if (currentWindow != reservedWindow) {
                return currentWindow;
            }
            if (currentWindow.isExpired(clock.instant())) {
                return null;
            }
            switch (outcome) {
                case SUCCESS -> currentWindow.completeSuccess();
                case FAILURE -> currentWindow.completeFailure();
                case UNCOUNTED -> currentWindow.releaseAttempt();
            }
            return currentWindow.isEmpty() ? null : currentWindow;
        });
    }

    private long retryAfterSeconds(AttemptWindow window, Instant now) {
        if (!window.hasReachedFailureLimit(properties.maxLoginFailures())) {
            return 1; // Other login requests are still finishing.
        }
        return remainingSeconds(window.expiresAt(), now);
    }

    private long remainingSeconds(Instant expiresAt, Instant now) {
        Duration remainingTime = Duration.between(now, expiresAt);
        long remainingSeconds = remainingTime.toSeconds();
        if (remainingTime.getNano() > 0) {
            remainingSeconds++;
        }
        return Math.max(1, remainingSeconds);
    }

    private record LoginKey(String email, String clientAddress) {
    }

    private record RequestKey(RequestOperation operation, String subject) {
    }

    private record RequestWindow(int requests, Instant expiresAt) {
    }

    private enum RequestOperation {
        REGISTRATION, RECOVERY_EMAIL, RECOVERY_IP, VERIFICATION_RESEND,
        PASSWORD_RESET_TOKEN, EMAIL_VERIFICATION_TOKEN
    }

    private enum AttemptOutcome {
        SUCCESS, FAILURE, UNCOUNTED
    }
}
