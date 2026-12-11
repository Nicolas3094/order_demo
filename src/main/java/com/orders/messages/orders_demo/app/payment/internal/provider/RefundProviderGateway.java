package com.orders.messages.orders_demo.app.payment.internal.provider;

public interface RefundProviderGateway {
    RefundProviderResult lookupRefund(RefundProviderLookup refundLookup);
}
