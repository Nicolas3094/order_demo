package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.util.UUID;

public record RefundRecoveryRequest(
        UUID paymentRefundId,
        String providerPaymentRef,
        boolean canRetryCreation) {

}
