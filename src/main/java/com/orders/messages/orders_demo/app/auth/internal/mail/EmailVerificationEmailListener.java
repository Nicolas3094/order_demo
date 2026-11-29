package com.orders.messages.orders_demo.app.auth.internal.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class EmailVerificationEmailListener {
    private static final Logger LOGGER = LoggerFactory.getLogger(EmailVerificationEmailListener.class);
    private final EmailVerificationEmailSender emailVerificationEmailSender;

    public EmailVerificationEmailListener(EmailVerificationEmailSender emailVerificationEmailSender) {
        this.emailVerificationEmailSender = emailVerificationEmailSender;
    }

    /** Sends only after commit, without delaying the HTTP response for SMTP. */
    @Async
    @TransactionalEventListener
    public void sendAfterCommit(EmailVerificationRequested emailVerificationRequested) {
        try {
            emailVerificationEmailSender.sendEmailVerification(emailVerificationRequested.email(),
                    emailVerificationRequested.rawToken(), emailVerificationRequested.expiresAt());
        } catch (MailException exception) {
            // Do not log addresses or raw tokens, or reveal account existence in HTTP errors.
            LOGGER.warn("Email verification message could not be delivered. Check SMTP configuration.");
        }
    }
}
