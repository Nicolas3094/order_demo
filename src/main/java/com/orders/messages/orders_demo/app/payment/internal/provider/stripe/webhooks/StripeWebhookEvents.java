package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Represents the webhooks sent by Stripe API.
 */
public enum StripeWebhookEvents {
    PAYMENT_SUCCEEDED("payment_intent.succeeded"),
    CHECKOUT_EXPIRED("checkout.session.expired"),
    REFUND_CREATED("refund.created"),
    REFUND_UPDATED("refund.updated"),
    REFUND_FAILED("refund.failed"),
    CHARGE_DISPUTE_REINSTATED("charge.dispute.funds_reinstated"),
    CHARGE_REFUNDED("charge.refunded"),
    REVIEW_CLOSED("review.closed"),
    CHECKOUT_ASYNC_PAYMENT_FAILED("checkout.session.async_payment_failed"),
    UNKNOWN("unknown");

    private static final Map<String, StripeWebhookEvents> MAP_NAME_TO_EVENT = Arrays
            .stream(StripeWebhookEvents.values())
            .collect(Collectors.toMap(StripeWebhookEvents::getName, Function.identity()));

    private final String name;

    public String getName() {
        return name;
    }

    private StripeWebhookEvents(String name) {
        this.name = name;
    }

    public static StripeWebhookEvents getFromName(String name) {
        return MAP_NAME_TO_EVENT.getOrDefault(name, UNKNOWN);
    }

    public boolean compareName(String name) {
        return this.name.equals(name);
    }

    @Override
    public String toString() {
        return name;
    }

}
