package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.math.BigDecimal;
import java.util.UUID;

import com.orders.messages.orders_demo.app.common.enums.Currency;

/**
 * Stored payment data supplied after the local creation transaction completes.
 * This internal request must be built from the payment attempt, not from client prices.
 *
 * @param paymentAttemptId local attempt used for correlation and external idempotency
 * @param amount total in major units as persisted on the attempt
 * @param currency currency persisted on the attempt
 */
public record StripeCheckoutRequest(UUID paymentAttemptId, BigDecimal amount, Currency currency) {
}
