package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "payments.stripe")
public record StripeProperties(String apiKey) {
}