package com.orders.messages.orders_demo.app.payment.internal;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.Check;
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
@Check(name = "ck_payment_checkout_pair", constraints = "(provider_checkout_id IS NULL AND checkout_url IS NULL) OR (provider_checkout_id IS NOT NULL AND checkout_url IS NOT NULL)")
@Table(name = "payment_attempt", uniqueConstraints = {
        @UniqueConstraint(name = "uk_idempotency_key", columnNames = "idempotency_key"),
        @UniqueConstraint(name = "uk_provider_provider_ref", columnNames = { "provider", "provider_ref" }),
        @UniqueConstraint(name = "uk_provider_checkout_id", columnNames = { "provider", "provider_checkout_id" })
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

    @Column(name = "provider_checkout_id", length = 255)
    private String providerCheckoutId;

    @Column(name = "checkout_url", length = 4096)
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

    /**
     * Associates a checkout with a processing attempt without replacing a previous association.
     * Both values are validated before either field changes. Repeating the same pair has no effect.
     *
     * @param providerCheckoutId checkout identifier returned by the selected provider
     * @param checkoutUrl        hosted checkout URL returned by that provider
     * @throws InvalidPaymentStateException if the attempt is not processing or already has another checkout
     * @throws IllegalArgumentException     if either value is blank or exceeds its column length
     * @throws NullPointerException         if either value is null
     */
    public void associateCheckout(String providerCheckoutId, String checkoutUrl) {

        validateCheckoutId(providerCheckoutId);

        validateCheckoutUrl(checkoutUrl);

        if (status != PaymentStatus.PROCESSING) {
            throw new InvalidPaymentStateException("Only processing payments can be associated with checkout.");
        }

        if (this.providerCheckoutId != null || this.checkoutUrl != null) {

            if (providerCheckoutId.equals(this.providerCheckoutId) && checkoutUrl.equals(this.checkoutUrl)) {
                return;
            }
            throw new InvalidPaymentStateException("Payment already has a different checkout association.");
        }

        this.providerCheckoutId = providerCheckoutId;
        this.checkoutUrl = checkoutUrl;
    }

    private static void validateCheckoutId(String providerCheckoutId) {

        Objects.requireNonNull(providerCheckoutId, "Provider checkout ID is required.");

        if (providerCheckoutId.isBlank() || providerCheckoutId.length() > 255) {
            throw new IllegalArgumentException("Provider checkout ID must contain between 1 and 255 characters.");
        }
    }

    private static void validateCheckoutUrl(String checkoutUrl) {

        Objects.requireNonNull(checkoutUrl, "Checkout URL is required.");

        if (checkoutUrl.isBlank() || checkoutUrl.length() > 4096) {
            throw new IllegalArgumentException("Checkout URL must contain between 1 and 4096 characters.");
        }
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
            validateCheckoutId(providerCheckoutId);
            this.providerCheckoutId = providerCheckoutId;
            return this;
        }

        public Builder checkoutUrl(String checkoutUrl) {
            validateCheckoutUrl(checkoutUrl);
            this.checkoutUrl = checkoutUrl;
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
            if ((providerCheckoutId == null) != (checkoutUrl == null)) {
                throw new IllegalStateException("Provider checkout ID and checkout URL must be provided together.");
            }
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
