package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.math.BigDecimal;

import com.orders.messages.orders_demo.app.common.enums.Currency;

public record PaymentProviderLookup(
        PaymentProvider provider,
        String providerCheckoutId,
        String providerRef,
        BigDecimal amount,
        Currency currency) {
}
