package com.orders.messages.orders_demo.app.auth.internal.exceptions;

public class InvalidPasswordChangeException extends RuntimeException {
    public InvalidPasswordChangeException() {
        super("New password must be different from the current password.");
    }
}
