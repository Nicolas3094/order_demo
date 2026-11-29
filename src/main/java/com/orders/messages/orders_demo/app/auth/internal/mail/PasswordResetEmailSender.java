package com.orders.messages.orders_demo.app.auth.internal.mail;

import java.time.Instant;

public interface PasswordResetEmailSender {
    void sendPasswordReset(String email, String rawToken, Instant expiresAt);
}
