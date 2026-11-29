package com.orders.messages.orders_demo.app.auth.internal.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

@ExtendWith(MockitoExtension.class)
class SmtpPasswordResetEmailSenderTest {
    @Mock
    private JavaMailSender javaMailSender;
    private SmtpPasswordResetEmailSender passwordResetEmailSender;

    @BeforeEach
    void setUp() {
        passwordResetEmailSender = new SmtpPasswordResetEmailSender(
                javaMailSender, "no-reply@orders-demo.local", "http://localhost:3000/reset-password");
    }

    @Test
    void sendPasswordReset_ShouldSendLinkToAccountEmailWithExpiration() {
        Instant expiresAt = Instant.parse("2030-01-01T12:15:00Z");

        passwordResetEmailSender.sendPasswordReset("customer@example.com", "raw-reset-token", expiresAt);

        var emailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender).send(emailCaptor.capture());
        var passwordResetEmail = emailCaptor.getValue();
        assertThat(passwordResetEmail.getTo()).containsExactly("customer@example.com");
        assertThat(passwordResetEmail.getFrom()).isEqualTo("no-reply@orders-demo.local");
        assertThat(passwordResetEmail.getSubject()).isEqualTo("Reset your Orders Demo password");
        assertThat(passwordResetEmail.getText()).contains(
                "http://localhost:3000/reset-password?token=raw-reset-token", expiresAt.toString());
    }

    @Test
    void sendPasswordReset_WhenSmtpFails_ShouldPropagateFailureToListener() {
        var smtpFailure = new MailSendException("Local mailbox is unavailable.");
        doThrow(smtpFailure).when(javaMailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> passwordResetEmailSender.sendPasswordReset(
                "customer@example.com", "raw-reset-token", Instant.now())).isSameAs(smtpFailure);
    }
}
