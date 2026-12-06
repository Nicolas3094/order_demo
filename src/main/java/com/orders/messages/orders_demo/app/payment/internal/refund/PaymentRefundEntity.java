package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.Check;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundReason;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;

/** Stores one full-refund operation and the confirmed results received from its provider. */
@Entity
@Check(name = "ck_payment_refund_amount_positive", constraints = "amount > 0")
@Table(name = "payment_refund", uniqueConstraints = {
        @UniqueConstraint(name = "uk_refund_idempotency_key", columnNames = "idempotency_key"),
        @UniqueConstraint(name = "uk_refund_provider_reference", columnNames = { "provider", "provider_refund_id" })
})
public class PaymentRefundEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "payment_id", nullable = false, updatable = false, foreignKey = @ForeignKey(name = "fk_refund_payment"))
    private PaymentAttemptEntity paymentAttempt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private PaymentProvider provider;

    @Column(name = "provider_payment_ref", nullable = false, updatable = false, length = 255)
    private String providerPaymentRef;

    @Column(name = "provider_refund_id", length = 255)
    private String providerRefundId;

    @Column(name = "idempotency_key", nullable = false, updatable = false, length = 64)
    private String idempotencyKey;

    @Column(nullable = false, updatable = false, precision = 38, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private Currency currency;

    @Enumerated(EnumType.STRING)
    @Column(updatable = false)
    private RefundReason reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RefundStatus status;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    private Long version;

    public void markAsPending(String providerRefundId) {
        applyProviderStatus(providerRefundId, RefundStatus.PENDING);
    }

    public void markAsRequiresAction(String providerRefundId) {
        applyProviderStatus(providerRefundId, RefundStatus.REQUIRES_ACTION);
    }

    public void markAsSucceeded(String providerRefundId) {
        applyProviderStatus(providerRefundId, RefundStatus.SUCCEEDED);
    }

    public void markAsCancelled(String providerRefundId) {
        applyProviderStatus(providerRefundId, RefundStatus.CANCELLED);
    }

    /** Records a confirmed failure, including a refund returned by the bank after an earlier success. */
    public void markAsFailed(String providerRefundId, String failureReason) {

        String validatedReference = validateProviderReference(providerRefundId);

        String validatedFailureReason = requireText(failureReason, "Refund failure reason", 500);

        if (RefundStatus.FAILED == status) {
            if (!validatedFailureReason.equals(this.failureReason)) {
                throw new InvalidPaymentStateException("Failed refund has a different failure reason.");
            }
            return;
        }
        if (RefundStatus.CANCELLED == status) {
            throw new InvalidPaymentStateException("Cancelled refunds cannot be marked as failed.");
        }

        this.providerRefundId = validatedReference;
        this.failureReason = validatedFailureReason;
        this.status = RefundStatus.FAILED;
    }

    private void applyProviderStatus(String providerRefundId, RefundStatus requestedStatus) {
        String validatedReference = validateProviderReference(providerRefundId);
        if (status == requestedStatus) {
            return;
        }
        if (status == RefundStatus.SUCCEEDED || status == RefundStatus.FAILED || status == RefundStatus.CANCELLED) {
            throw new InvalidPaymentStateException("Closed refunds cannot change to " + requestedStatus + ".");
        }

        this.providerRefundId = validatedReference;
        this.status = requestedStatus;
    }

    private String validateProviderReference(String providerRefundId) {
        String validatedReference = requireText(providerRefundId, "Provider refund ID", 255);

        if (this.providerRefundId != null && !this.providerRefundId.equals(validatedReference)) {
            throw new InvalidPaymentStateException("Refund has a different provider reference.");
        }

        return validatedReference;
    }

    private static String requireText(String value, String field, int maximumLength) {
        Objects.requireNonNull(value, field + " is required.");

        if (value.isBlank() || value.length() > maximumLength) {
            throw new IllegalArgumentException(field + " must contain between 1 and " + maximumLength + " characters.");
        }

        return value;
    }

    private static BigDecimal validateAmount(BigDecimal amount) {
        Objects.requireNonNull(amount, "Payment amount is required.");
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("Refund amount must be positive.");
        }
        BigDecimal validatedAmount;
        try {
            validatedAmount = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException invalidScale) {
            throw new IllegalArgumentException("Refund amount must have at most two decimal places.", invalidScale);
        }
        if (validatedAmount.precision() > 38) {
            throw new IllegalArgumentException("Refund amount exceeds the supported precision.");
        }
        return validatedAmount;
    }

    protected PaymentRefundEntity() {
    }

    private PaymentRefundEntity(Builder builder) {
        PaymentAttemptEntity payment = Objects.requireNonNull(builder.paymentAttempt, "Payment attempt is required.");
        Objects.requireNonNull(payment.getId(), "Payment attempt must be persisted before creating a refund.");

        if (payment.getStatus() != PaymentStatus.SUCCEEDED) {
            throw new InvalidPaymentStateException("Only succeeded payments can be refunded.");
        }

        PaymentProvider paymentProvider = Objects.requireNonNull(
                payment.getProvider(), "Payment provider is required.");

        if (paymentProvider == PaymentProvider.NONE) {
            throw new InvalidPaymentStateException("A payment without a provider cannot be refunded.");
        }

        this.id = builder.id;
        this.paymentAttempt = payment;
        this.provider = paymentProvider;
        this.providerPaymentRef = requireText(payment.getProviderRef(), "Provider payment reference", 255);
        this.idempotencyKey = requireText(builder.idempotencyKey, "Idempotency key", 64);
        this.currency = Objects.requireNonNull(payment.getCurrency(), "Payment currency is required.");
        this.amount = validateAmount(payment.getAmount());
        this.reason = builder.reason;
        this.status = RefundStatus.CREATED;
    }

    public static Builder builder() {
        return new Builder();
    }

    public UUID getId() {
        return id;
    }

    public PaymentAttemptEntity getPaymentAttempt() {
        return paymentAttempt;
    }

    public PaymentProvider getProvider() {
        return provider;
    }

    public String getProviderPaymentRef() {
        return providerPaymentRef;
    }

    public String getProviderRefundId() {
        return providerRefundId;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public Currency getCurrency() {
        return currency;
    }

    public RefundReason getReason() {
        return reason;
    }

    public RefundStatus getStatus() {
        return status;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Long getVersion() {
        return version;
    }

    public static final class Builder {
        private UUID id;
        private PaymentAttemptEntity paymentAttempt;
        private String idempotencyKey;
        private RefundReason reason;

        public Builder id(UUID id) {
            this.id = Objects.requireNonNull(id, "Refund ID is required.");
            return this;
        }

        public Builder paymentAttempt(PaymentAttemptEntity paymentAttempt) {
            this.paymentAttempt = Objects.requireNonNull(paymentAttempt, "Payment attempt is required.");
            return this;
        }

        public Builder idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = requireText(idempotencyKey, "Idempotency key", 64);
            return this;
        }

        public Builder reason(RefundReason reason) {
            this.reason = reason;
            return this;
        }

        public PaymentRefundEntity build() {
            return new PaymentRefundEntity(this);
        }
    }

    @Override
    public int hashCode() {
        return PaymentRefundEntity.class.hashCode();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof PaymentRefundEntity refund)) {
            return false;
        }
        return getId() != null && getId().equals(refund.getId());
    }
}
