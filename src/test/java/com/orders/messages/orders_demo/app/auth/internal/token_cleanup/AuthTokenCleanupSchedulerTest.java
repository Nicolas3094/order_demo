package com.orders.messages.orders_demo.app.auth.internal.token_cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.annotation.Scheduled;

@ExtendWith(MockitoExtension.class)
class AuthTokenCleanupSchedulerTest {
    @Mock
    private AuthTokenCleanupService authTokenCleanupService;
    @InjectMocks
    private AuthTokenCleanupScheduler authTokenCleanupScheduler;

    @Test
    void deleteExpiredTokens_ShouldDelegateToTransactionalService() {
        authTokenCleanupScheduler.deleteExpiredTokens();

        verify(authTokenCleanupService).deleteExpiredTokens();
    }

    @Test
    void shouldScheduleHourlyCleanupWithConfigurableInitialDelay() throws Exception {
        var cleanupMethod = AuthTokenCleanupScheduler.class.getDeclaredMethod("deleteExpiredTokens");
        var scheduledConfiguration = cleanupMethod.getAnnotation(Scheduled.class);

        assertThat(scheduledConfiguration).isNotNull();
        assertThat(scheduledConfiguration.fixedDelayString())
                .isEqualTo("${app.auth.token-cleanup.fixed-delay:3600000}");
        assertThat(scheduledConfiguration.initialDelayString())
                .isEqualTo("${app.auth.token-cleanup.initial-delay:3600000}");
    }
}
