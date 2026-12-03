package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.math.BigDecimal;
import java.util.UUID;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;

/** Immutable payment snapshot used outside the database transaction, without a managed entity. */
public record PaymentCheckoutData(
        UUID paymentAttemptId,
        PaymentProvider provider,
        BigDecimal amount,
        Currency currency,
        String providerCheckoutId,
        String checkoutUrl,
        StripeCheckoutRequest checkoutRequest) {

    public PaymentCheckoutData(UUID paymentAttemptId, PaymentProvider provider, BigDecimal amount, Currency currency,
            String providerCheckoutId, String checkoutUrl) {
        this(paymentAttemptId, provider, amount, currency, providerCheckoutId, checkoutUrl,
                new StripeCheckoutRequest(paymentAttemptId, amount, currency));
    }
}
