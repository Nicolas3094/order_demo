package com.orders.messages.orders_demo.app.auth.internal.mail;

import java.time.Instant;

public interface EmailVerificationEmailSender {
    void sendEmailVerification(String email, String rawToken, Instant expiresAt);
}
