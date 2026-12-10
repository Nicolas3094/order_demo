package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.Refund;
import com.stripe.model.StripeCollection;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import com.stripe.param.RefundListParams;

/**
 * Sends full refund requests to Stripe using the original PaymentIntent.
 * The local refund ID is included in metadata to link webhook events to our database.
 * It also forms the idempotency key used when retrying the same request.
 * This service returns Stripe's response without changing local entities.
 */
@Service
public class StripeRefundService {
    private final StripeClient stripeClient;

    /**
     * Creates the service with the configured Stripe client.
     *
     * @param stripeClient client used to send requests to Stripe
     */
    public StripeRefundService(StripeClient stripeClient) {
        this.stripeClient = stripeClient;
    }

    /**
     * Requests a full refund with an optional reason.
     * No amount is sent, so Stripe refunds the remaining refundable amount.
     * The same local refund ID must be reused when retrying this operation.
     * A returned refund may still be pending; the caller must check its status.
     * Call this method outside a database transaction.
     *
     * @param paymentRefundId ID of the refund already stored in our database
     * @param paymentIntentId Stripe PaymentIntent reference for the original payment
     * @param reason          refund reason, or {@code null} to leave it unspecified
     * @return the refund returned by Stripe, including its reference and status
     * @throws IllegalArgumentException if the local refund ID is null or the
     *                                  PaymentIntent reference is null or blank
     * @throws StripeException          if the Stripe request fails; this does not always mean
     *                                  that Stripe did not create the refund
     */
    public Refund createRefund(UUID paymentRefundId, String paymentIntentId, RefundCreateParams.Reason reason)
            throws StripeException {

        if (!StringUtils.hasText(paymentIntentId)) {
            throw new IllegalArgumentException("Payment intent ID is required.");
        }

        if (paymentRefundId == null) {
            throw new IllegalArgumentException("Payment refund is required.");
        }

        RefundCreateParams.Builder builder = RefundCreateParams.builder()
                .putMetadata("paymentRefundId", paymentRefundId.toString())
                .setPaymentIntent(paymentIntentId);

        if (reason != null) {
            builder.setReason(reason);
        }

        var requestOptions = RequestOptions.builder()
                .setIdempotencyKey("refund:" + paymentRefundId)
                .build();
        return stripeClient.v1()
                .refunds()
                .create(builder.build(), requestOptions);
    }

    /**
     * Requests a full refund without specifying a reason.
     * Uses the same metadata and idempotency rules as
     * {@link #createRefund(UUID, String, RefundCreateParams.Reason)}.
     *
     * @param paymentRefundId ID of the refund already stored in our database
     * @param paymentIntentId Stripe PaymentIntent reference for the original payment
     * @return the refund returned by Stripe
     * @throws IllegalArgumentException if either identifier is missing or invalid
     * @throws StripeException          if the Stripe request fails
     */
    public Refund createRefund(UUID paymentRefundId, String paymentIntentId)
            throws StripeException {
        return createRefund(paymentRefundId, paymentIntentId, null);
    }

    public Optional<Refund> retrieveStripeRefund(String providerRefundId) throws StripeException {
        return Optional.of(stripeClient.v1().refunds().retrieve(providerRefundId));
    }

    public Optional<Refund> retrieveStripeRefundFromMetadata(String providerPaymentRef, String metadataKey,
            String metadataValue)
            throws StripeException {
        StripeCollection<Refund> refunds = stripeClient.v1()
                .refunds()
                .list(RefundListParams.builder()
                        .setPaymentIntent(providerPaymentRef)
                        .setLimit(100L)
                        .build());

        for (var refund : refunds.autoPagingIterable()) {
            if (refund.getMetadata() != null
                    && refund.getPaymentIntent().equals(providerPaymentRef)
                    && refund.getMetadata().containsKey(metadataKey)
                    && metadataValue.equals(refund.getMetadata().get(metadataKey))) {
                return Optional.of(refund);
            }
        }
        return Optional.empty();
    }

}
