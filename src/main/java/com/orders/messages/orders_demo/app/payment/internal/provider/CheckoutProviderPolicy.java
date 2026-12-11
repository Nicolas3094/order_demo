package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.time.Duration;
import java.math.BigDecimal;
import java.util.UUID;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import java.util.Objects;
import org.springframework.util.StringUtils;

/** Local configuration for saving and safely replaying a provider checkout request. */
public record CheckoutProviderPolicy(String successUrl, String cancelUrl, String apiVersion,
        int requestVersion, Duration recoveryWindow) {
    public CheckoutProviderPolicy {
        if (!StringUtils.hasText(apiVersion) || requestVersion < 1) {
            throw new IllegalStateException("Checkout request versions must be defined.");
        }
        Objects.requireNonNull(recoveryWindow, "Checkout recovery window is required.");
        if (recoveryWindow.isNegative() || recoveryWindow.isZero()) {
            throw new IllegalStateException("Checkout recovery window must be positive.");
        }
    }
    /** Captures current return URLs only for a new request, never during replay. */
    public CheckoutProviderRequest prepareRequest(UUID paymentId, BigDecimal amount, Currency currency) {
        if (!StringUtils.hasText(successUrl) || !StringUtils.hasText(cancelUrl)) {
            throw new IllegalStateException("Checkout return URLs are required before preparing a checkout.");
        }
        return new CheckoutProviderRequest(paymentId, amount, currency, successUrl, cancelUrl);
    }

}
