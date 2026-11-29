package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class AuthRateLimitPropertiesTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(AuthRateLimitConfiguration.class);

    @Test
    void shouldBindDefaultAuthenticationLimits() {
        contextRunner.run(context -> {
            var properties = context.getBean(AuthRateLimitProperties.class);
            assertThat(properties.maxLoginFailures()).isEqualTo(5);
            assertThat(properties.loginWindow()).isEqualTo(Duration.ofMinutes(15));
            assertThat(properties.maxRegistrationRequests()).isEqualTo(5);
            assertThat(properties.registrationWindow()).isEqualTo(Duration.ofHours(1));
            assertThat(properties.maxRecoveryRequests()).isEqualTo(3);
            assertThat(properties.maxRecoveryRequestsPerIp()).isEqualTo(20);
            assertThat(properties.recoveryWindow()).isEqualTo(Duration.ofMinutes(15));
            assertThat(properties.maxVerificationResends()).isEqualTo(1);
            assertThat(properties.verificationResendWindow()).isEqualTo(Duration.ofMinutes(1));
            assertThat(properties.maxTokenAttempts()).isEqualTo(10);
            assertThat(properties.tokenAttemptWindow()).isEqualTo(Duration.ofMinutes(1));
        });
    }

    @Test
    void shouldAllowConfiguredLimits() {
        contextRunner.withPropertyValues("app.auth.rate-limit.max-login-failures=3",
                "app.auth.rate-limit.login-window=2m",
                "app.auth.rate-limit.max-registration-requests=7",
                "app.auth.rate-limit.registration-window=2h",
                "app.auth.rate-limit.max-recovery-requests=4",
                "app.auth.rate-limit.recovery-window=10m",
                "app.auth.rate-limit.max-recovery-requests-per-ip=30",
                "app.auth.rate-limit.max-verification-resends=2",
                "app.auth.rate-limit.verification-resend-window=2m",
                "app.auth.rate-limit.max-token-attempts=8",
                "app.auth.rate-limit.token-attempt-window=3m").run(context -> {
            var properties = context.getBean(AuthRateLimitProperties.class);
            assertThat(properties.maxLoginFailures()).isEqualTo(3);
            assertThat(properties.loginWindow()).isEqualTo(Duration.ofMinutes(2));
            assertThat(properties.maxRegistrationRequests()).isEqualTo(7);
            assertThat(properties.registrationWindow()).isEqualTo(Duration.ofHours(2));
            assertThat(properties.maxRecoveryRequests()).isEqualTo(4);
            assertThat(properties.recoveryWindow()).isEqualTo(Duration.ofMinutes(10));
            assertThat(properties.maxRecoveryRequestsPerIp()).isEqualTo(30);
            assertThat(properties.maxVerificationResends()).isEqualTo(2);
            assertThat(properties.verificationResendWindow()).isEqualTo(Duration.ofMinutes(2));
            assertThat(properties.maxTokenAttempts()).isEqualTo(8);
            assertThat(properties.tokenAttemptWindow()).isEqualTo(Duration.ofMinutes(3));
        });
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, -1 })
    void shouldRejectNonPositiveMaximumFailures(int maximumFailures) {
        assertThatThrownBy(() -> new AuthRateLimitProperties(maximumFailures, Duration.ofMinutes(15)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Maximum login failures must be positive.");
    }

    @ParameterizedTest
    @ValueSource(longs = { 0, -1 })
    void shouldRejectNonPositiveWindow(long windowSeconds) {
        assertThatThrownBy(() -> new AuthRateLimitProperties(5, Duration.ofSeconds(windowSeconds)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Login window must be positive.");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "app.auth.rate-limit.max-registration-requests=0",
            "app.auth.rate-limit.registration-window=0s",
            "app.auth.rate-limit.max-recovery-requests=0",
            "app.auth.rate-limit.recovery-window=0s",
            "app.auth.rate-limit.max-recovery-requests-per-ip=0",
            "app.auth.rate-limit.max-verification-resends=0",
            "app.auth.rate-limit.verification-resend-window=0s",
            "app.auth.rate-limit.max-token-attempts=0",
            "app.auth.rate-limit.token-attempt-window=0s" })
    void shouldRejectInvalidRequestLimitsAtStartup(String invalidProperty) {
        contextRunner.withPropertyValues(invalidProperty).run(context -> assertThat(context).hasFailed());
    }
}
