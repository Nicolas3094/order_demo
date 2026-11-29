package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;

import com.orders.messages.orders_demo.app.auth.internal.exceptions.AuthRateLimitExceededException;
import com.orders.messages.orders_demo.app.auth.internal.exceptions.InvalidCredentialsException;

@ExtendWith(MockitoExtension.class)
class AuthAttemptLimiterTest {
    private static final Instant FIXED_TIME = Instant.parse("2030-01-01T12:00:00Z");
    private static final String EMAIL = "account@example.com";
    private static final String CLIENT_ADDRESS = "192.0.2.10";
    @Mock
    private Clock clock;
    @Mock
    private Supplier<String> loginOperation;
    private AuthAttemptLimiter authAttemptLimiter;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(FIXED_TIME);
        authAttemptLimiter = new AuthAttemptLimiter(clock, new AuthRateLimitProperties(2, Duration.ofMinutes(15)));
    }

    @Test
    void executeLogin_WhenFailureLimitIsReached_ShouldRejectBeforeExecutingLogin() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);

        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception ->
                        assertThat(exception.getRetryAfterSeconds()).isEqualTo(900));
        verifyNoInteractions(loginOperation);
    }

    @Test
    void executeLogin_WhenSuccessful_ShouldClearEarlierFailures() {
        failLogin(EMAIL, CLIENT_ADDRESS);

        String loginResponse = authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> "login-ok");

        assertThat(loginResponse).isEqualTo("login-ok");
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);
        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                .isInstanceOf(AuthRateLimitExceededException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = { 0, 1 })
    void executeLogin_WhenWindowExpires_ShouldAllowLoginAgain(long secondsAfterDeadline) {
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(900 + secondsAfterDeadline));

        String loginResponse = authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> "login-ok");

        assertThat(loginResponse).isEqualTo("login-ok");
    }

    @Test
    void executeLogin_WhenLessThanOneSecondRemains_ShouldRoundRetryAfterUp() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(900).minusNanos(1));

        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception ->
                        assertThat(exception.getRetryAfterSeconds()).isEqualTo(1));
    }

    @Test
    void executeLogin_WhenRejectedAgain_ShouldNotExtendWindow() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(60));
        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception ->
                        assertThat(exception.getRetryAfterSeconds()).isEqualTo(840));
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(900));

        assertThat(authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> "login-ok")).isEqualTo("login-ok");
    }

    @Test
    void executeLogin_WhenEmailCasingDiffers_ShouldShareFailureCounter() {
        failLogin("Account@Example.com", CLIENT_ADDRESS);
        failLogin("account@example.com", CLIENT_ADDRESS);

        assertThatThrownBy(() -> authAttemptLimiter.executeLogin("ACCOUNT@EXAMPLE.COM", CLIENT_ADDRESS, loginOperation))
                .isInstanceOf(AuthRateLimitExceededException.class);
    }

    @Test
    void executeLogin_WhenClientAddressDiffers_ShouldUseIndependentCounter() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);

        assertThat(authAttemptLimiter.executeLogin(EMAIL, "192.0.2.20", () -> "login-ok")).isEqualTo("login-ok");
    }

    @Test
    void executeLogin_WhenEmailDiffers_ShouldUseIndependentCounter() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        failLogin(EMAIL, CLIENT_ADDRESS);

        assertThat(authAttemptLimiter.executeLogin("other@example.com", CLIENT_ADDRESS, () -> "login-ok"))
                .isEqualTo("login-ok");
    }

    @Test
    void executeLogin_WhenDatabaseFails_ShouldReleaseSlotWithoutClearingEarlierFailures() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        var databaseFailure = new DataAccessResourceFailureException("Database is unavailable.");

        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> {
            throw databaseFailure;
        })).isSameAs(databaseFailure);

        failLogin(EMAIL, CLIENT_ADDRESS);
        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                .isInstanceOf(AuthRateLimitExceededException.class);
    }

    @Test
    void executeLogin_WhenAllSlotsAreActive_ShouldRejectAdditionalRequestWithoutRunningIt() throws Exception {
        var activeLogins = new CountDownLatch(2);
        var releaseLogins = new CountDownLatch(1);
        var loginExecutor = Executors.newFixedThreadPool(2);
        try {
            var firstLogin = loginExecutor.submit(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> {
                completeLoginAfterSignal(activeLogins, releaseLogins);
                throw new InvalidCredentialsException();
            }));
            var secondLogin = loginExecutor.submit(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> {
                completeLoginAfterSignal(activeLogins, releaseLogins);
                throw new InvalidCredentialsException();
            }));
            assertThat(activeLogins.await(10, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                    .isInstanceOfSatisfying(AuthRateLimitExceededException.class, exception ->
                            assertThat(exception.getRetryAfterSeconds()).isEqualTo(1));
            verifyNoInteractions(loginOperation);
            releaseLogins.countDown();
            assertThatThrownBy(() -> firstLogin.get(20, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(InvalidCredentialsException.class);
            assertThatThrownBy(() -> secondLogin.get(20, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(InvalidCredentialsException.class);
            assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                    .isInstanceOf(AuthRateLimitExceededException.class);
        } finally {
            releaseLogins.countDown();
            loginExecutor.shutdownNow();
            assertThat(loginExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void executeLogin_WhenOneRequestSucceeds_ShouldKeepOtherActiveRequestReserved() throws Exception {
        var activeLogin = new CountDownLatch(1);
        var releaseLogin = new CountDownLatch(1);
        var loginExecutor = Executors.newSingleThreadExecutor();
        try {
            var pendingLogin = loginExecutor.submit(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS,
                    () -> completeLoginAfterSignal(activeLogin, releaseLogin)));
            assertThat(activeLogin.await(10, TimeUnit.SECONDS)).isTrue();

            assertThat(authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> "login-ok")).isEqualTo("login-ok");
            failLogin(EMAIL, CLIENT_ADDRESS);

            assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                    .isInstanceOf(AuthRateLimitExceededException.class);
            verifyNoInteractions(loginOperation);
            releaseLogin.countDown();
            assertThat(pendingLogin.get(20, TimeUnit.SECONDS)).isEqualTo("login-ok");
        } finally {
            releaseLogin.countDown();
            loginExecutor.shutdownNow();
            assertThat(loginExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void executeLogin_WhenExpiredAttemptFinishes_ShouldNotChargeReplacementWindow() throws Exception {
        var activeLogin = new CountDownLatch(1);
        var releaseLogin = new CountDownLatch(1);
        var loginExecutor = Executors.newSingleThreadExecutor();
        try {
            var expiredLogin = loginExecutor.submit(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, () -> {
                completeLoginAfterSignal(activeLogin, releaseLogin);
                throw new InvalidCredentialsException();
            }));
            assertThat(activeLogin.await(10, TimeUnit.SECONDS)).isTrue();
            when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(901));
            failLogin(EMAIL, CLIENT_ADDRESS);

            releaseLogin.countDown();
            assertThatThrownBy(() -> expiredLogin.get(20, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCauseInstanceOf(InvalidCredentialsException.class);

            failLogin(EMAIL, CLIENT_ADDRESS);
            assertThatThrownBy(() -> authAttemptLimiter.executeLogin(EMAIL, CLIENT_ADDRESS, loginOperation))
                    .isInstanceOf(AuthRateLimitExceededException.class);
        } finally {
            releaseLogin.countDown();
            loginExecutor.shutdownNow();
            assertThat(loginExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void removeExpiredWindows_ShouldDiscardExpiredKeysAndKeepActiveWindow() {
        failLogin(EMAIL, CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(600));
        failLogin("other@example.com", CLIENT_ADDRESS);
        when(clock.instant()).thenReturn(FIXED_TIME.plusSeconds(900));

        authAttemptLimiter.removeExpiredWindows();

        var storedWindows = (Map<?, ?>) ReflectionTestUtils.getField(authAttemptLimiter, "attemptWindows");
        assertThat(storedWindows).hasSize(1);
    }

    private void failLogin(String email, String clientAddress) {
        assertThatThrownBy(() -> authAttemptLimiter.executeLogin(email, clientAddress, () -> {
            throw new InvalidCredentialsException();
        })).isInstanceOf(InvalidCredentialsException.class);
    }

    private String completeLoginAfterSignal(CountDownLatch activeLogins, CountDownLatch releaseLogins) {
        activeLogins.countDown();
        try {
            assertThat(releaseLogins.await(10, TimeUnit.SECONDS)).isTrue();
            return "login-ok";
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Login interrupted.", exception);
        }
    }
}
