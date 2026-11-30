package com.orders.messages.orders_demo.app.payment.internal;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.Version;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;

@Entity
@Table(name = "payment_attempt", uniqueConstraints = {
        @UniqueConstraint(name = "uk_idempotency_key", columnNames = "idempotency_key"),
        @UniqueConstraint(name = "uk_provider_provider_ref", columnNames = { "provider", "provider_ref" })
})
public class PaymentAttemptEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentProvider provider;

    @Column(nullable = false)
    private BigDecimal amount;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private PaymentStatus status;

    @Column(nullable = false, length = 64)
    private String idempotencyKey;

    /** Gateway returning value */
    @Column(length = 100)
    private String providerRef;

    @Column(length = 500)
    private String failureMessage;

    private Integer failureCode;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private Currency currency;

    private String providerCheckoutId;

    private String checkoutUrl;

    @Version
    @Column(nullable = false, columnDefinition = "bigint default 0")
    private Long version;

    @CreationTimestamp
    private Instant createdAt;

    @UpdateTimestamp
    private Instant updatedAt;

    protected PaymentAttemptEntity() {
    }

    private PaymentAttemptEntity(Builder builder) {
        this.id = builder.id;
        this.orderId = builder.orderId;
        this.amount = builder.amount;
        this.provider = builder.provider;
        this.providerRef = builder.providerRef;
        this.failureMessage = builder.failureMessage;
        this.failureCode = builder.failureCode;
        this.idempotencyKey = builder.idempotencyKey;
        this.status = builder.status;
        this.currency = builder.currency;
        this.providerCheckoutId = builder.providerCheckoutId;
        this.checkoutUrl = builder.checkoutUrl;
    }

    public UUID getId() {
        return id;
    }

    public UUID getOrderId() {
        return orderId;
    }

    public PaymentProvider getProvider() {
        return provider;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getProviderRef() {
        return providerRef;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    public Integer getFailureCode() {
        return failureCode;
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

    public Currency getCurrency() {
        return currency;
    }

    public void startProcessing() {
        if (status != PaymentStatus.CREATED) {
            throw new InvalidPaymentStateException("Only created payments can start processing.");
        }
        status = PaymentStatus.PROCESSING;
    }

    public void markAsSucceeded(String providerReference) {
        if (status != PaymentStatus.PROCESSING) {
            throw new InvalidPaymentStateException("Only processing payments can be marked as succeeded.");
        }
        status = PaymentStatus.SUCCEEDED;
        providerRef = providerReference;
    }

    public void markAsFailed(Integer code, String message) {
        if (status != PaymentStatus.PROCESSING) {
            throw new InvalidPaymentStateException("Only processing payments can fail.");
        }
        status = PaymentStatus.FAILED;
        failureCode = code;
        failureMessage = message;
    }

    public void cancel() {
        if (status != PaymentStatus.CREATED && status != PaymentStatus.PROCESSING) {
            throw new InvalidPaymentStateException("Only created or processing payments can be cancelled.");
        }
        status = PaymentStatus.CANCELLED;
    }

    public static final class Builder {
        private UUID id;
        private UUID orderId;
        private BigDecimal amount = BigDecimal.ZERO;
        private PaymentProvider provider = PaymentProvider.NONE;
        private String providerRef;
        private String failureMessage;
        private Integer failureCode;
        private Currency currency = Currency.MXN;
        private String idempotencyKey = UUID.randomUUID().toString();
        private PaymentStatus status = PaymentStatus.CREATED;
        private String providerCheckoutId;
        private String checkoutUrl;

        public Builder providerCheckoutId(String providerCheckoutId) {
            this.providerCheckoutId = Objects.requireNonNull(providerCheckoutId);
            if (providerCheckoutId.isBlank()) {
                throw new IllegalArgumentException("Idempotency key cannot be blank.");
            }
            return this;
        }

        public Builder checkoutUrl(String checkoutUrl) {
            this.checkoutUrl = Objects.requireNonNull(checkoutUrl);
            if (checkoutUrl.isBlank()) {
                throw new IllegalArgumentException("Idempotency key cannot be blank.");
            }
            return this;
        }

        public Builder id(UUID id) {
            this.id = Objects.requireNonNull(id, "Payment ID must not be null.");
            return this;
        }

        public Builder orderId(UUID orderId) {
            this.orderId = Objects.requireNonNull(
                    orderId, "Order ID must not be null.");
            return this;
        }

        public Builder currency(Currency currency) {
            this.currency = Objects.requireNonNull(currency);
            return this;
        }

        public Builder amount(BigDecimal amount) {
            this.amount = Objects.requireNonNull(
                    amount, "Amount must not be null.");

            if (amount.signum() != 1) {
                throw new IllegalArgumentException("Amount must be positive.");
            }

            return this;
        }

        public Builder provider(PaymentProvider provider) {
            this.provider = Objects.requireNonNull(provider, "Provider must not be null.");
            return this;
        }

        public Builder idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "Idempotency key must not be null.");

            if (idempotencyKey.isBlank()) {
                throw new IllegalArgumentException("Idempotency key cannot be blank.");
            }

            return this;
        }

        public Builder status(PaymentStatus status) {
            this.status = Objects.requireNonNull(status, "Status must not be null.");
            return this;
        }

        public Builder providerRef(String providerRef) {
            this.providerRef = Objects.requireNonNull(providerRef, "Provider reference must not be null.");

            if (providerRef.isBlank()) {
                throw new IllegalArgumentException("Provider reference cannot be blank.");
            }

            return this;
        }

        public Builder failureMessage(String failureMessage) {
            this.failureMessage = Objects.requireNonNull(failureMessage, "Failure message must not be null.");
            return this;
        }

        public Builder failureCode(Integer failureCode) {
            this.failureCode = Objects.requireNonNull(failureCode, "Failure code must not be null.");

            if (failureCode < 400 || failureCode > 599) {
                throw new IllegalArgumentException("Failure code must reference an HTTP error code.");
            }

            return this;
        }

        public PaymentAttemptEntity build() {
            return new PaymentAttemptEntity(this);
        }

    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (!(obj instanceof PaymentAttemptEntity other))
            return false;
        return Objects.equals(id, other.id);
    }

    public String getProviderCheckoutId() {
        return providerCheckoutId;
    }

    public String getCheckoutUrl() {
        return checkoutUrl;
    }

}
