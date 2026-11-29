package com.orders.messages.orders_demo.app.auth.internal.security;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "app.auth.rate-limit")
public record AuthRateLimitProperties(
        @DefaultValue("5") int maxLoginFailures,
        @DefaultValue("15m") Duration loginWindow) {
    public AuthRateLimitProperties {
        Objects.requireNonNull(loginWindow, "Login window is required.");
        if (maxLoginFailures < 1) {
            throw new IllegalArgumentException("Maximum login failures must be positive.");
        }
        if (loginWindow.isZero() || loginWindow.isNegative()) {
            throw new IllegalArgumentException("Login window must be positive.");
        }
    }
}
