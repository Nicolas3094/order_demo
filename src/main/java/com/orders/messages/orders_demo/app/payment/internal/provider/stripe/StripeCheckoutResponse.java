package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

/**
 * External session data to persist before presenting the checkout to the customer.
 * Creating a session does not confirm that payment succeeded.
 *
 * @param sessionId   Stripe Checkout Session identifier
 * @param checkoutUrl hosted payment page URL
 */
public record StripeCheckoutResponse(String sessionId, String checkoutUrl) {
}
