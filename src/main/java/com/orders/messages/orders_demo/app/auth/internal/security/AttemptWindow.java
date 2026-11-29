package com.orders.messages.orders_demo.app.auth.internal.security;

import java.time.Instant;

/** Mutable only inside the limiter's atomic map operations. */
final class AttemptWindow {
    private final Instant expiresAt;
    private int failedAttempts;
    private int activeAttempts;

    AttemptWindow(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    Instant expiresAt() {
        return expiresAt;
    }

    boolean isExpired(Instant now) {
        return !now.isBefore(expiresAt);
    }

    boolean isFull(int maximumAttempts) {
        return failedAttempts + activeAttempts >= maximumAttempts;
    }

    boolean hasReachedFailureLimit(int maximumFailures) {
        return failedAttempts >= maximumFailures;
    }

    void startAttempt() {
        activeAttempts++;
    }

    void completeFailure() {
        activeAttempts--;
        failedAttempts++;
    }

    void completeSuccess() {
        activeAttempts--;
        failedAttempts = 0;
    }

    void releaseAttempt() {
        activeAttempts--;
    }

    boolean isEmpty() {
        return failedAttempts == 0 && activeAttempts == 0;
    }
}
