package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

/** Shared local failure details so webhooks and reconciliation recognize the same result. */
public final class StripeAsyncPaymentFailure {
    public static final String EVENT_TYPE = "checkout.session.async_payment_failed";
    public static final int CODE = 402;
    public static final String MESSAGE = "Stripe asynchronous payment failed.";

    private StripeAsyncPaymentFailure() {
    }
}
