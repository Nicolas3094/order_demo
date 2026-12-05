package com.orders.messages.orders_demo.app.payment.internal.refund;

import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;

/** Converts stored refunds into public responses. */
public final class PaymentRefundMapper {

    private PaymentRefundMapper() {
    }

    public static PaymentRefundResponse toResponse(PaymentRefundEntity paymentRefund) {
        return PaymentRefundResponse.builder()
                .id(paymentRefund.getId())
                .paymentAttemptId(paymentRefund.getPaymentAttempt().getId())
                .amount(paymentRefund.getAmount())
                .currency(paymentRefund.getCurrency())
                .status(paymentRefund.getStatus())
                .reason(paymentRefund.getReason())
                .failureReason(paymentRefund.getFailureReason())
                .createdAt(paymentRefund.getCreatedAt())
                .updatedAt(paymentRefund.getUpdatedAt())
                .build();
    }
}
