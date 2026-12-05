package com.orders.messages.orders_demo.app.payment.internal.exceptions;

public class PaymentProviderException extends RuntimeException {
    public PaymentProviderException(String message) {
        super(message);
    }

    public PaymentProviderException(String message, Throwable cause) {
        super(message, cause);
    }

    public PaymentProviderException() {
        super("Payment checkout could not be initialized. Retry with the same idempotency key.");
    }
}
