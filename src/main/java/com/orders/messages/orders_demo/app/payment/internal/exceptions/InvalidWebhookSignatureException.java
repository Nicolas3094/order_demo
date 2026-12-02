package com.orders.messages.orders_demo.app.payment.internal.exceptions;

public class InvalidWebhookSignatureException extends RuntimeException {

    public InvalidWebhookSignatureException() {
        super("Invalid webhook signature.");
    }
}
