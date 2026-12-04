package com.orders.messages.orders_demo.app.auth.internal.token_cleanup;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AuthTokenCleanupScheduler {
    private final AuthTokenCleanupService authTokenCleanupService;

    public AuthTokenCleanupScheduler(AuthTokenCleanupService authTokenCleanupService) {
        this.authTokenCleanupService = authTokenCleanupService;
    }

    /** Runs hourly by default; the service owns the cleanup transaction. */
    @Scheduled(fixedDelayString = "${app.auth.token-cleanup.fixed-delay:3600000}", initialDelayString = "${app.auth.token-cleanup.initial-delay:3600000}")
    public void deleteExpiredTokens() {
        authTokenCleanupService.deleteExpiredTokens();
    }
}
