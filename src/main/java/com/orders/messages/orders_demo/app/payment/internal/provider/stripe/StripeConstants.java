package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

/**
 * Represents the Stripe's webhook events and status.
 */
public final class StripeConstants {
    private StripeConstants() {
    }

    public static final String EVENT_CREATED = "refund.created";
    public static final String EVENT_UPDATED = "refund.updated";
    public static final String EVENT_FAILED = "refund.failed";
    public static final String EVENT_FUNDS_REINSTATED = "charge.dispute.funds_reinstated";
    public static final String EVENT_REFUNDED = "charge.refunded";
    public static final String EVENT_REVIEW_CLOSED = "review.closed";

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_REQUIRE_ACTION = "requires_action";
    public static final String STATUS_CANCEL = "canceled";

}
