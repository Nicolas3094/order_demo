package com.orders.messages.orders_demo.app.auth.internal.mail;

import java.time.Instant;

/** Carries the verification token in memory until delivery after commit. */
public record EmailVerificationRequested(String email, String rawToken, Instant expiresAt) {
}
