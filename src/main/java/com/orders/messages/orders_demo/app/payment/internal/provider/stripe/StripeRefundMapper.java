package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.math.BigDecimal;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;
import com.stripe.model.Refund;

public final class StripeRefundMapper {

    private StripeRefundMapper() {

    }

    public static RefundProviderResult toResult(Refund refund, BigDecimal convertedAmount) {
        return new RefundProviderResult(
                RefundStatus.getFromName(refund.getStatus()),
                refund.getId(),
                refund.getPaymentIntent(),
                convertedAmount,
                Currency.getFromName(refund.getCurrency()),
                refund.getFailureReason());
    }
}
