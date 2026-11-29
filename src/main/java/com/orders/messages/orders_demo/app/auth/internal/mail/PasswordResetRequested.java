package com.orders.messages.orders_demo.app.auth.internal.mail;

import java.time.Instant;

/** Carries the raw token only in memory until the email is sent. */
public record PasswordResetRequested(String email, String rawToken, Instant expiresAt) {
}
