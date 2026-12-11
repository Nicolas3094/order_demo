package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderPolicy;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapsId;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;

/** Stores the first checkout request before the provider is called. Its values are never replaced on retry. */
@Entity
@Table(name = "payment_checkout_request")
public class PaymentCheckoutRequestEntity {
    @Id
    private UUID paymentId;
    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @MapsId
    @JoinColumn(name = "payment_id", nullable = false)
    @OnDelete(action = OnDeleteAction.CASCADE)
    private PaymentAttemptEntity payment;
    @Column(nullable = false)
    private BigDecimal amount;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Currency currency;
    @Column(nullable = false, length = 4096)
    private String successUrl;
    @Column(nullable = false, length = 4096)
    private String cancelUrl;
    @Column(nullable = false)
    private Instant preparedAt;
    @Column(nullable = false, length = 100)
    private String apiVersion;
    @Column(nullable = false)
    private int requestVersion;

    protected PaymentCheckoutRequestEntity() {
    }

    PaymentCheckoutRequestEntity(PaymentAttemptEntity payment, CheckoutProviderRequest request, Instant preparedAt,
            CheckoutProviderPolicy policy) {
        this.payment = payment;
        this.amount = request.amount();
        this.currency = request.currency();
        this.successUrl = request.successUrl();
        this.cancelUrl = request.cancelUrl();
        this.preparedAt = preparedAt;
        this.apiVersion = policy.apiVersion();
        this.requestVersion = policy.requestVersion();
    }

    public Instant getPreparedAt() {
        return preparedAt;
    }

    /** New request formats must use a new version; old requests must not be rebuilt with changed parameters. */
    public boolean usesCurrentRequestFormat(CheckoutProviderPolicy policy) {
        return requestVersion == policy.requestVersion() && policy.apiVersion().equals(apiVersion);
    }

    public CheckoutProviderRequest toProviderRequest() {
        return new CheckoutProviderRequest(paymentId, amount, currency, successUrl, cancelUrl);
    }
}
