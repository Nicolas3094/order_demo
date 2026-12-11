package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.util.UUID;

import com.orders.messages.orders_demo.app.payment.api.RefundReason;

public record RefundProviderRequest(
        UUID paymentRefundId,
        String providerPaymentRef,
        RefundReason reason) {

}
