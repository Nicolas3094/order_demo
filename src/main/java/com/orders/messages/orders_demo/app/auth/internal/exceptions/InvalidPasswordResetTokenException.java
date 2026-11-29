package com.orders.messages.orders_demo.app.auth.internal.exceptions;

public class InvalidPasswordResetTokenException extends RuntimeException {
    public InvalidPasswordResetTokenException() {
        super("Invalid or expired password reset token.");
    }
}
