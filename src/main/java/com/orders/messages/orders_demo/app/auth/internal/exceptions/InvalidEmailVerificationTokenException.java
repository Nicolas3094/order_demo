package com.orders.messages.orders_demo.app.auth.internal.exceptions;

public class InvalidEmailVerificationTokenException extends RuntimeException {
    public InvalidEmailVerificationTokenException() {
        super("Invalid or expired email verification token.");
    }
}
