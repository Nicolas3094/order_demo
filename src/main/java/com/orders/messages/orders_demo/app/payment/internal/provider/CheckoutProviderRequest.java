package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.math.BigDecimal;
import java.util.UUID;
import com.orders.messages.orders_demo.app.common.enums.Currency;

/** Original payment and return URL values, reused unchanged when retrying checkout. */
public record CheckoutProviderRequest(UUID paymentAttemptId, BigDecimal amount, Currency currency,
        String successUrl, String cancelUrl) {
}
