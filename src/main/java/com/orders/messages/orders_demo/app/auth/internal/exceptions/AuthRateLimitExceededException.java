package com.orders.messages.orders_demo.app.auth.internal.exceptions;

public class AuthRateLimitExceededException extends RuntimeException {
    private final long retryAfterSeconds;

    public AuthRateLimitExceededException(long retryAfterSeconds) {
        this("Too many login attempts. Try again later.", retryAfterSeconds);
    }

    public AuthRateLimitExceededException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
