package com.orders.messages.orders_demo.app.payment.internal.provider;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.refund.RefundRecoveryRequest;

/** Queries existing refunds without initiating or retrying a refund operation. */
public interface RefundProviderGateway {
    PaymentProvider provider();

    /** Returns confirmed data or UNKNOWN; provider request failures must be reported as exceptions. */
    RefundProviderResult lookupRefund(RefundProviderLookup refundLookup);

    RefundProviderResult recoverRefund(RefundRecoveryRequest refundRecoveryRequest);

    RefundProviderResult createRefund(RefundProviderRequest refundRequest);
}
