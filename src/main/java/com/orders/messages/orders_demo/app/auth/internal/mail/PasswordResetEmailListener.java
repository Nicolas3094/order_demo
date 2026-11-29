package com.orders.messages.orders_demo.app.auth.internal.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class PasswordResetEmailListener {
    private static final Logger LOGGER = LoggerFactory.getLogger(PasswordResetEmailListener.class);
    private final PasswordResetEmailSender passwordResetEmailSender;

    public PasswordResetEmailListener(PasswordResetEmailSender passwordResetEmailSender) {
        this.passwordResetEmailSender = passwordResetEmailSender;
    }

    /** Sends only after commit, without delaying the HTTP response for SMTP. */
    @Async
    @TransactionalEventListener
    public void sendAfterCommit(PasswordResetRequested passwordResetRequested) {
        try {
            passwordResetEmailSender.sendPasswordReset(passwordResetRequested.email(),
                    passwordResetRequested.rawToken(), passwordResetRequested.expiresAt());
        } catch (MailException exception) {
            // Do not log addresses or raw tokens, or reveal account existence in HTTP errors.
            LOGGER.warn("Password reset email could not be delivered. Check SMTP configuration.");
        }
    }
}
