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
    void shouldBindDefaultFiveFailuresAndFifteenMinuteWindow() {
        contextRunner.run(context -> {
            var properties = context.getBean(AuthRateLimitProperties.class);
            assertThat(properties.maxLoginFailures()).isEqualTo(5);
            assertThat(properties.loginWindow()).isEqualTo(Duration.ofMinutes(15));
        });
    }

    @Test
    void shouldAllowConfiguredLimits() {
        contextRunner.withPropertyValues("app.auth.rate-limit.max-login-failures=3",
                "app.auth.rate-limit.login-window=2m").run(context -> {
            var properties = context.getBean(AuthRateLimitProperties.class);
            assertThat(properties.maxLoginFailures()).isEqualTo(3);
            assertThat(properties.loginWindow()).isEqualTo(Duration.ofMinutes(2));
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
}
