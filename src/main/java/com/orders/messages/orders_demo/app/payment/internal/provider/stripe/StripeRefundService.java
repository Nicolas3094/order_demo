package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;

@Service
public class StripeRefundService {
    private final StripeClient stripeClient;

    public StripeRefundService(StripeClient stripeClient) {
        this.stripeClient = stripeClient;
    }

    public Refund createRefund(String paymentIntentId, String idempotencyKey, RefundCreateParams.Reason reason)
            throws StripeException {

        if (!StringUtils.hasText(paymentIntentId)) {
            throw new IllegalArgumentException("Payment intent ID is required.");
        }

        if (!StringUtils.hasText(idempotencyKey)) {
            throw new IllegalArgumentException("Idempotency key is required.");
        }

        RefundCreateParams.Builder builder = RefundCreateParams.builder()
                .setPaymentIntent(paymentIntentId);

        if (reason != null) {
            builder.setReason(reason);
        }

        var requestOptions = RequestOptions.builder()
                .setIdempotencyKey("refund:" + idempotencyKey)
                .build();

        return stripeClient.v1()
                .refunds()
                .create(builder.build(), requestOptions);
    }

    public Refund createRefund(String paymentIntentId, String idempotencyKey)
            throws StripeException {
        return createRefund(paymentIntentId, idempotencyKey, null);
    }

}
