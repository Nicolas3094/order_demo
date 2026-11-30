package com.orders.messages.orders_demo.app.order.api;

import java.math.BigDecimal;
import java.util.UUID;

import com.orders.messages.orders_demo.app.common.enums.Currency;

/**
 * Provides the order identifiers, currency, and total used to create a payment attempt.
 */
public record OrderData(
        UUID orderId,
        UUID customerId,
        Currency currency,
        BigDecimal amountTotal) {

}
