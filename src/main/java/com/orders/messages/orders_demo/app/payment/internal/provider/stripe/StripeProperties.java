package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Stripe credentials and hosted Checkout return URLs supplied through configuration.
 *
 * @param apiKey     private API credential used only by the backend client
 * @param successUrl frontend URL shown after completing Checkout; not proof of payment
 * @param cancelUrl  frontend URL used when leaving Checkout
 */
@ConfigurationProperties(prefix = "payments.stripe")
public record StripeProperties(String apiKey,
        String webhookSecret,
        String successUrl,
        String cancelUrl) {
}