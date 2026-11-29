package com.orders.messages.orders_demo.app.auth.internal.exceptions;

public class AuthRateLimitExceededException extends RuntimeException {
    private final long retryAfterSeconds;

    public AuthRateLimitExceededException(long retryAfterSeconds) {
        super("Too many login attempts. Try again later.");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
