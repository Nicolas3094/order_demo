package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

/**
 * Represents the Stripe's webhook events and status.
 */
public final class StripeConstants {
    private StripeConstants() {
    }

    public static final String PAYMENT_INTENT_EVENT_SUCCEEDED = "payment_intent.succeeded";

    public static final String CHECKOUT_SESSION_EVENT_EXPIRED = "checkout.session.expired";

    public static final String REFUND_EVENT_CREATED = "refund.created";
    public static final String REFUND_EVENT_UPDATED = "refund.updated";
    public static final String REFUND_EVENT_FAILED = "refund.failed";
    public static final String CHARGE_EVENT_FUNDS_REINSTATED = "charge.dispute.funds_reinstated";
    public static final String CHARGE_EVENT_REFUNDED = "charge.refunded";
    public static final String REVIEW_EVENT_CLOSED = "review.closed";

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_SUCCEEDED = "succeeded";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_REQUIRE_ACTION = "requires_action";
    public static final String STATUS_CANCEL = "canceled";

    public static final String CHECKOUT_ASYNC_EVENT_FAILED = "checkout.session.async_payment_failed";
    public static final int CHECKOUT_ASYNC_FAILED_CODE = 402;
    public static final String CHECKOUT_ASYNC_FAILED_MESSAGE = "Stripe asynchronous payment failed.";

}
