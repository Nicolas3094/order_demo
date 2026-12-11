package com.orders.messages.orders_demo.app.payment.internal.provider;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;

/** Provider adapter for checkout creation; remote operations must run outside database transactions. */
public interface CheckoutProviderGateway {
    PaymentProvider provider();

    /** Returns local configuration only. This method must never contact the provider. */
    CheckoutProviderPolicy policy();

    /** Creates or replays the original request with an operation-specific idempotency key. */
    CheckoutProviderResult createCheckout(CheckoutProviderRequest checkoutRequest);
}
