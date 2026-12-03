package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.math.BigDecimal;
import java.util.UUID;

import com.orders.messages.orders_demo.app.common.enums.Currency;

/** Payment and return URL values used to repeat the same Stripe request with the same idempotency key. */
public record StripeCheckoutRequest(UUID paymentAttemptId, BigDecimal amount, Currency currency,
        String successUrl, String cancelUrl) {

    /** Builds a request with current configured URLs when no stored request is supplied. */
    public StripeCheckoutRequest(UUID paymentAttemptId, BigDecimal amount, Currency currency) {
        this(paymentAttemptId, amount, currency, null, null);
    }
}
