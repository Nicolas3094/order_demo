package com.orders.messages.orders_demo.app.payment.api;

import java.util.UUID;

/** A locally persisted checkout association; its existence does not confirm payment. */
public record PaymentCheckoutResponse(
        UUID paymentAttemptId,
        PaymentProvider provider,
        String providerCheckoutId,
        String checkoutUrl) {
}
