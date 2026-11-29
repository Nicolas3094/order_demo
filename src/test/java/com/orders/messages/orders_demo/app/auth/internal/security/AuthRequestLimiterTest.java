package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.orders.messages.orders_demo.app.auth.internal.exceptions.AuthRateLimitExceededException;

@ExtendWith(MockitoExtension.class)
class AuthRequestLimiterTest {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String CLIENT_ADDRESS = "192.0.2.10";
    @Mock
    private Clock clock;
    private AuthAttemptLimiter authAttemptLimiter;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
        var properties = new AuthRateLimitProperties(2, Duration.ofMinutes(15),
                2, Duration.ofHours(1), 2, Duration.ofMinutes(15), 3,
                1, Duration.ofMinutes(1), 2, Duration.ofMinutes(1));
        authAttemptLimiter = new AuthAttemptLimiter(clock, properties);
    }

    @Test
    void checkRegistration_ShouldLimitByAddressAndReportRemainingSeconds() {
        authAttemptLimiter.checkRegistration(CLIENT_ADDRESS);
        authAttemptLimiter.checkRegistration(CLIENT_ADDRESS);

        assertThatThrownBy(() -> authAttemptLimiter.checkRegistration(CLIENT_ADDRESS))
                .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception -> {
                    assertThat(exception.getRetryAfterSeconds()).isEqualTo(3600);
                    assertThat(exception).hasMessage("Too many authentication requests. Try again later.");
                });
        authAttemptLimiter.checkRegistration("192.0.2.20");
    }

    @Test
    void checkPasswordRecovery_ShouldLimitSameEmailAcrossDifferentAddresses() {
        authAttemptLimiter.checkPasswordRecovery("Account@example.com", CLIENT_ADDRESS);
        authAttemptLimiter.checkPasswordRecovery("account@example.com", CLIENT_ADDRESS);

        assertThatThrownBy(() -> authAttemptLimiter.checkPasswordRecovery("ACCOUNT@example.com", "192.0.2.20"))
                .isInstanceOf(AuthRateLimitExceededException.class);
    }

    @Test
    void checkPasswordRecovery_ShouldLimitAddressEvenWhenEmailChanges() {
        authAttemptLimiter.checkPasswordRecovery("first@example.com", CLIENT_ADDRESS);
        authAttemptLimiter.checkPasswordRecovery("second@example.com", CLIENT_ADDRESS);
        authAttemptLimiter.checkPasswordRecovery("third@example.com", CLIENT_ADDRESS);

        assertThatThrownBy(() -> authAttemptLimiter.checkPasswordRecovery("fourth@example.com", CLIENT_ADDRESS))
                .isInstanceOf(AuthRateLimitExceededException.class);
        authAttemptLimiter.checkPasswordRecovery("fourth@example.com", "192.0.2.20");
    }

    @Test
    void checkVerificationResend_ShouldLimitOnlyRequestedAccountAndAllowAgainAtDeadline() {
        UUID accountId = UUID.randomUUID();
        authAttemptLimiter.checkVerificationResend(accountId);

        assertThatThrownBy(() -> authAttemptLimiter.checkVerificationResend(accountId))
                .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception ->
                        assertThat(exception.getRetryAfterSeconds()).isEqualTo(60));
        authAttemptLimiter.checkVerificationResend(UUID.randomUUID());
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        authAttemptLimiter.checkVerificationResend(accountId);
    }

    @Test
    void checkTokens_ShouldKeepRecoveryAndVerificationBudgetsIndependent() {
        authAttemptLimiter.checkPasswordResetToken(CLIENT_ADDRESS);
        authAttemptLimiter.checkPasswordResetToken(CLIENT_ADDRESS);
        assertThatThrownBy(() -> authAttemptLimiter.checkPasswordResetToken(CLIENT_ADDRESS))
                .isInstanceOf(AuthRateLimitExceededException.class);

        authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS);
        authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS);
        assertThatThrownBy(() -> authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS))
                .isInstanceOf(AuthRateLimitExceededException.class);
        authAttemptLimiter.checkEmailVerificationToken("192.0.2.20");
    }

    @Test
    void checkRequests_WhenRejected_ShouldNotExtendWindow() {
        authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS);
        authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(59).plusNanos(1));

        assertThatThrownBy(() -> authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS))
                .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception ->
                        assertThat(exception.getRetryAfterSeconds()).isEqualTo(1));
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS);
    }

    @Test
    void removeExpiredWindows_ShouldRemoveExpiredRequestKeysAndKeepLongerWindow() {
        authAttemptLimiter.checkRegistration(CLIENT_ADDRESS);
        authAttemptLimiter.checkEmailVerificationToken(CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));

        authAttemptLimiter.removeExpiredWindows();

        var storedWindows = (Map<?, ?>) ReflectionTestUtils.getField(authAttemptLimiter, "requestWindows");
        assertThat(storedWindows).hasSize(1);
    }

    @Test
    void checkRegistration_ShouldAdmitOnlyConfiguredNumberOfSimultaneousRequests() throws Exception {
        var readyRequests = new CountDownLatch(3);
        var startRequests = new CountDownLatch(1);
        var requestExecutor = Executors.newFixedThreadPool(3);
        try {
            var firstRequest = requestExecutor.submit(() -> tryRegistration(readyRequests, startRequests));
            var secondRequest = requestExecutor.submit(() -> tryRegistration(readyRequests, startRequests));
            var thirdRequest = requestExecutor.submit(() -> tryRegistration(readyRequests, startRequests));
            assertThat(readyRequests.await(10, TimeUnit.SECONDS)).isTrue();

            startRequests.countDown();

            assertThat(List.of(firstRequest.get(20, TimeUnit.SECONDS), secondRequest.get(20, TimeUnit.SECONDS),
                    thirdRequest.get(20, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, true, false);
        } finally {
            startRequests.countDown();
            requestExecutor.shutdownNow();
            assertThat(requestExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private boolean tryRegistration(CountDownLatch readyRequests, CountDownLatch startRequests) throws Exception {
        readyRequests.countDown();
        assertThat(startRequests.await(10, TimeUnit.SECONDS)).isTrue();
        try {
            authAttemptLimiter.checkRegistration(CLIENT_ADDRESS);
            return true;
        } catch (AuthRateLimitExceededException exception) {
            return false;
        }
    }
}
