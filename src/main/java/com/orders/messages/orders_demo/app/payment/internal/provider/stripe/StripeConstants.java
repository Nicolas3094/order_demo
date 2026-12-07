package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

/**
 * Represents the Stripe's webhook events and status.
 */
public final class StripeConstants {
    private StripeConstants() {
    }

    public static final int CHECKOUT_ASYNC_FAILED_CODE = 402;
    public static final String CHECKOUT_ASYNC_FAILED_MESSAGE = "Stripe asynchronous payment failed.";

}
