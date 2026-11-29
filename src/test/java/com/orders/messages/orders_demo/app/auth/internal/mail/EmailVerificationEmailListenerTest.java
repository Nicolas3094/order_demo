package com.orders.messages.orders_demo.app.auth.internal.mail;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;

@ExtendWith(MockitoExtension.class)
class EmailVerificationEmailListenerTest {
    @Mock
    private EmailVerificationEmailSender emailVerificationEmailSender;
    @InjectMocks
    private EmailVerificationEmailListener emailVerificationEmailListener;

    @Test
    void sendAfterCommit_ShouldForwardEmailTokenAndExpirationToSender() {
        var emailVerificationRequested = new EmailVerificationRequested(
                "account@example.com", "raw-reset-token", Instant.parse("2030-01-01T12:15:00Z"));

        emailVerificationEmailListener.sendAfterCommit(emailVerificationRequested);

        verify(emailVerificationEmailSender).sendEmailVerification(emailVerificationRequested.email(),
                emailVerificationRequested.rawToken(), emailVerificationRequested.expiresAt());
    }

    @Test
    void sendAfterCommit_WhenMailFails_ShouldNotExposeFailureToRequester() {
        var emailVerificationRequested = new EmailVerificationRequested(
                "account@example.com", "raw-reset-token", Instant.parse("2030-01-01T12:15:00Z"));
        doThrow(new MailSendException("Local mailbox is unavailable."))
                .when(emailVerificationEmailSender).sendEmailVerification(emailVerificationRequested.email(),
                        emailVerificationRequested.rawToken(), emailVerificationRequested.expiresAt());

        assertThatCode(() -> emailVerificationEmailListener.sendAfterCommit(emailVerificationRequested))
                .doesNotThrowAnyException();
    }
}
