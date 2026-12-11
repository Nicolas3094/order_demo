package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.math.BigDecimal;
import java.util.UUID;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.orders.messages.orders_demo.app.common.enums.Currency;

/** Immutable payment snapshot used outside the database transaction, without a managed entity. */
public record PaymentCheckoutData(
        UUID paymentAttemptId,
        PaymentProvider provider,
        BigDecimal amount,
        Currency currency,
        String providerCheckoutId,
        String checkoutUrl,
        CheckoutProviderRequest checkoutRequest) {

    public PaymentCheckoutData(UUID paymentAttemptId, PaymentProvider provider, BigDecimal amount, Currency currency,
            String providerCheckoutId, String checkoutUrl) {
        this(paymentAttemptId, provider, amount, currency, providerCheckoutId, checkoutUrl,
                new CheckoutProviderRequest(paymentAttemptId, amount, currency, null, null));
    }
}
