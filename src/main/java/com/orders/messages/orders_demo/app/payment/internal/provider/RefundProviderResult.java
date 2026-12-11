package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.math.BigDecimal;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;

/**
 * Refund data returned by a provider lookup, without provider SDK objects.
 * Amounts use major currency units, such as 246.00 rather than 24600 cents.
 *
 * @param status             normalized refund status; UNKNOWN when no supported status is confirmed
 * @param providerRefundId   provider reference identifying the refund
 * @param providerPaymentRef provider reference identifying the original payment
 * @param amount             refund amount in major currency units
 * @param currency           currency reported by the provider
 * @param failureReason      failure details, or null when none are reported
 */
public record RefundProviderResult(
        RefundStatus status,
        String providerRefundId,
        String providerPaymentRef,
        BigDecimal amount,
        Currency currency,
        String failureReason) {
}
