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
class SmtpEmailVerificationEmailSenderTest {
    @Mock
    private JavaMailSender javaMailSender;
    private SmtpEmailVerificationEmailSender emailVerificationEmailSender;

    @BeforeEach
    void setUp() {
        emailVerificationEmailSender = new SmtpEmailVerificationEmailSender(
                javaMailSender, "no-reply@orders-demo.local", "http://localhost:3000/verify-email");
    }

    @Test
    void sendEmailVerification_ShouldSendLinkToAccountEmailWithExpiration() {
        Instant expiresAt = Instant.parse("2030-01-01T12:15:00Z");

        emailVerificationEmailSender.sendEmailVerification("customer@example.com", "raw-reset-token", expiresAt);

        var emailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender).send(emailCaptor.capture());
        var emailVerificationEmail = emailCaptor.getValue();
        assertThat(emailVerificationEmail.getTo()).containsExactly("customer@example.com");
        assertThat(emailVerificationEmail.getFrom()).isEqualTo("no-reply@orders-demo.local");
        assertThat(emailVerificationEmail.getSubject()).isEqualTo("Verify your Orders Demo email");
        assertThat(emailVerificationEmail.getText()).contains(
                "http://localhost:3000/verify-email?token=raw-reset-token", expiresAt.toString());
    }

    @Test
    void sendEmailVerification_WhenSmtpFails_ShouldPropagateFailureToListener() {
        var smtpFailure = new MailSendException("Local mailbox is unavailable.");
        doThrow(smtpFailure).when(javaMailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> emailVerificationEmailSender.sendEmailVerification(
                "customer@example.com", "raw-reset-token", Instant.now())).isSameAs(smtpFailure);
    }
}
