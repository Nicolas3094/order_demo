package com.orders.messages.orders_demo.app.payment.internal.exceptions;

public class PaymentProviderException extends RuntimeException {
    public PaymentProviderException() {
        super("Payment checkout could not be initialized. Retry with the same idempotency key.");
    }
}
