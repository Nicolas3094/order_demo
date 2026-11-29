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
class PasswordResetEmailListenerTest {
    @Mock
    private PasswordResetEmailSender passwordResetEmailSender;
    @InjectMocks
    private PasswordResetEmailListener passwordResetEmailListener;

    @Test
    void sendAfterCommit_ShouldForwardEmailTokenAndExpirationToSender() {
        var passwordResetRequested = new PasswordResetRequested(
                "account@example.com", "raw-reset-token", Instant.parse("2030-01-01T12:15:00Z"));

        passwordResetEmailListener.sendAfterCommit(passwordResetRequested);

        verify(passwordResetEmailSender).sendPasswordReset(passwordResetRequested.email(),
                passwordResetRequested.rawToken(), passwordResetRequested.expiresAt());
    }

    @Test
    void sendAfterCommit_WhenMailFails_ShouldNotExposeFailureToRequester() {
        var passwordResetRequested = new PasswordResetRequested(
                "account@example.com", "raw-reset-token", Instant.parse("2030-01-01T12:15:00Z"));
        doThrow(new MailSendException("Local mailbox is unavailable."))
                .when(passwordResetEmailSender).sendPasswordReset(passwordResetRequested.email(),
                        passwordResetRequested.rawToken(), passwordResetRequested.expiresAt());

        assertThatCode(() -> passwordResetEmailListener.sendAfterCommit(passwordResetRequested))
                .doesNotThrowAnyException();
    }
}
