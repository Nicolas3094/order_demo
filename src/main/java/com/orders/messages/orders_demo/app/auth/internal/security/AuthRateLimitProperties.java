package com.orders.messages.orders_demo.app.auth.internal.security;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "app.auth.rate-limit")
public record AuthRateLimitProperties(
        @DefaultValue("5") int maxLoginFailures,
        @DefaultValue("15m") Duration loginWindow,
        @DefaultValue("5") int maxRegistrationRequests,
        @DefaultValue("1h") Duration registrationWindow,
        @DefaultValue("3") int maxRecoveryRequests,
        @DefaultValue("15m") Duration recoveryWindow,
        @DefaultValue("20") int maxRecoveryRequestsPerIp,
        @DefaultValue("1") int maxVerificationResends,
        @DefaultValue("1m") Duration verificationResendWindow,
        @DefaultValue("10") int maxTokenAttempts,
        @DefaultValue("1m") Duration tokenAttemptWindow) {

    @ConstructorBinding
    public AuthRateLimitProperties {
        Objects.requireNonNull(loginWindow, "Login window is required.");
        if (maxLoginFailures < 1) {
            throw new IllegalArgumentException("Maximum login failures must be positive.");
        }
        if (loginWindow.isZero() || loginWindow.isNegative()) {
            throw new IllegalArgumentException("Login window must be positive.");
        }
        validateLimit("Registration", maxRegistrationRequests, registrationWindow);
        validateLimit("Password recovery", maxRecoveryRequests, recoveryWindow);
        validateLimit("Verification resend", maxVerificationResends, verificationResendWindow);
        validateLimit("Token validation", maxTokenAttempts, tokenAttemptWindow);
        if (maxRecoveryRequestsPerIp < 1) {
            throw new IllegalArgumentException("Password recovery IP limit must be positive.");
        }
    }

    public AuthRateLimitProperties(int maxLoginFailures, Duration loginWindow) {
        this(maxLoginFailures, loginWindow, 5, Duration.ofHours(1), 3, Duration.ofMinutes(15),
                20, 1, Duration.ofMinutes(1), 10, Duration.ofMinutes(1));
    }

    private static void validateLimit(String name, int maximumRequests, Duration window) {
        Objects.requireNonNull(window, name + " window is required.");
        if (maximumRequests < 1) {
            throw new IllegalArgumentException(name + " limit must be positive.");
        }
        if (window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException(name + " window must be positive.");
        }
    }
}
