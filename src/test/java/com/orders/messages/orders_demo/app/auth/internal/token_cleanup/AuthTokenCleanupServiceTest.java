package com.orders.messages.orders_demo.app.auth.internal.token_cleanup;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import com.orders.messages.orders_demo.app.auth.internal.access_token.AccessTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.email_verification.EmailVerificationTokenRepository;
import com.orders.messages.orders_demo.app.auth.internal.password_reset.PasswordResetTokenRepository;

@ExtendWith(MockitoExtension.class)
class AuthTokenCleanupServiceTest {
    @Mock
    private AccessTokenRepository accessTokenRepository;
    @Mock
    private PasswordResetTokenRepository passwordResetTokenRepository;
    @Mock
    private EmailVerificationTokenRepository emailVerificationTokenRepository;
    @Mock
    private Clock clock;
    @InjectMocks
    private AuthTokenCleanupService authTokenCleanupService;

    @Test
    void deleteExpiredTokens_ShouldUseSameEvaluationTimeForAllRepositories() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        when(clock.instant()).thenReturn(expirationTime, expirationTime.plusSeconds(1));

        authTokenCleanupService.deleteExpiredTokens();

        verify(clock).instant();
        verify(accessTokenRepository).deleteByExpiresAtLessThanEqual(expirationTime);
        verify(passwordResetTokenRepository).deleteByExpiresAtLessThanEqual(expirationTime);
        verify(emailVerificationTokenRepository).deleteByExpiresAtLessThanEqual(expirationTime);
    }

    @Test
    void deleteExpiredTokens_WhenRepositoryFails_ShouldPropagateFailure() {
        Instant expirationTime = Instant.parse("2030-01-01T12:00:00Z");
        when(clock.instant()).thenReturn(expirationTime);
        var databaseFailure = new DataAccessResourceFailureException("Database unavailable.");
        when(accessTokenRepository.deleteByExpiresAtLessThanEqual(expirationTime)).thenThrow(databaseFailure);

        assertThatThrownBy(() -> authTokenCleanupService.deleteExpiredTokens()).isSameAs(databaseFailure);

        verifyNoInteractions(passwordResetTokenRepository, emailVerificationTokenRepository);
    }
}
