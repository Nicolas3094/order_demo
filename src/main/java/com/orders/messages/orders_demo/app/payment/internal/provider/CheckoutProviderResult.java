package com.orders.messages.orders_demo.app.payment.internal.provider;

/** Provider reference and hosted checkout URL, ready for local association. */
public record CheckoutProviderResult(String providerCheckoutId, String checkoutUrl) {
}
