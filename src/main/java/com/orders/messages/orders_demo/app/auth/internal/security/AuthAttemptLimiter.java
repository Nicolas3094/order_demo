package com.orders.messages.orders_demo.app.auth.internal.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.auth.internal.exceptions.AuthRateLimitExceededException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;

/** In-memory login limits for a single application instance. */
@Component
public class AuthAttemptLimiter {
    private final ConcurrentHashMap<LoginKey, AttemptWindow> attemptWindows = new ConcurrentHashMap<>();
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

    @Scheduled(fixedDelayString = "${app.auth.rate-limit.cleanup-interval:60000}",
            initialDelayString = "${app.auth.rate-limit.cleanup-interval:60000}")
    public void removeExpiredWindows() {
        Instant now = clock.instant();
        attemptWindows.keySet().forEach(loginKey -> attemptWindows.computeIfPresent(loginKey,
                (key, window) -> window.isExpired(now) ? null : window));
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
        Duration remainingTime = Duration.between(now, window.expiresAt());
        long remainingSeconds = remainingTime.toSeconds();
        if (remainingTime.getNano() > 0) {
            remainingSeconds++;
        }
        return Math.max(1, remainingSeconds);
    }

    private record LoginKey(String email, String clientAddress) {
    }

    private enum AttemptOutcome {
        SUCCESS, FAILURE, UNCOUNTED
    }
}
