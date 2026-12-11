package com.orders.messages.orders_demo.app.payment.internal.provider;

/** Queries existing refunds without initiating or retrying a refund operation. */
public interface RefundProviderGateway {
    /** Returns confirmed data or UNKNOWN; provider request failures must be reported as exceptions. */
    RefundProviderResult lookupRefund(RefundProviderLookup refundLookup);
}
