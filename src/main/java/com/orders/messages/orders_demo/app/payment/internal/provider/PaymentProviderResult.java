package com.orders.messages.orders_demo.app.payment.internal.provider;

public record PaymentProviderResult(
        PaymentProviderOutcome outcome,
        String providerRef,
        Integer failureCode,
        String failureMessage) {
}
