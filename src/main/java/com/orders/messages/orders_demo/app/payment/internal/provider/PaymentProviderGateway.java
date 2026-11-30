package com.orders.messages.orders_demo.app.payment.internal.provider;

import com.orders.messages.orders_demo.app.payment.internal.reconciliation.PaymentProviderResult;

/** Read-only lookup; must not initiate or retry a charge. */
public interface PaymentProviderGateway {
    PaymentProviderResult lookupPayment(PaymentProvider provider, String idempotencyKey, String providerRef);
}
