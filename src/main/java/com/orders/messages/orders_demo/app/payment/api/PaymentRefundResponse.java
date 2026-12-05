package com.orders.messages.orders_demo.app.payment.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import com.orders.messages.orders_demo.app.common.enums.Currency;

/** Public details of a refund and its current status. */
public record PaymentRefundResponse(
        UUID id,
        UUID paymentAttemptId,
        BigDecimal amount,
        Currency currency,
        RefundStatus status,
        RefundReason reason,
        String failureReason,
        Instant createdAt,
        Instant updatedAt) {

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private UUID id;
        private UUID paymentAttemptId;
        private BigDecimal amount;
        private Currency currency;
        private RefundStatus status;
        private RefundReason reason;
        private String failureReason;
        private Instant createdAt;
        private Instant updatedAt;

        public Builder id(UUID id) {
            this.id = id;
            return this;
        }

        public Builder paymentAttemptId(UUID paymentAttemptId) {
            this.paymentAttemptId = paymentAttemptId;
            return this;
        }

        public Builder amount(BigDecimal amount) {
            this.amount = amount;
            return this;
        }

        public Builder currency(Currency currency) {
            this.currency = currency;
            return this;
        }

        public Builder status(RefundStatus status) {
            this.status = status;
            return this;
        }

        public Builder reason(RefundReason reason) {
            this.reason = reason;
            return this;
        }

        public Builder failureReason(String failureReason) {
            this.failureReason = failureReason;
            return this;
        }

        public Builder createdAt(Instant createdAt) {
            this.createdAt = createdAt;
            return this;
        }

        public Builder updatedAt(Instant updatedAt) {
            this.updatedAt = updatedAt;
            return this;
        }

        public PaymentRefundResponse build() {
            return new PaymentRefundResponse(id, paymentAttemptId, amount, currency, status, reason,
                    failureReason, createdAt, updatedAt);
        }
    }
}
