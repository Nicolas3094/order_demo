package com.orders.messages.orders_demo.app.auth.internal.mail;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class SmtpPasswordResetEmailSenderIntegrationTest {
    @Container
    private static final GenericContainer<?> mailpit = new GenericContainer<>(
            DockerImageName.parse("axllent/mailpit:v1.27.4")).withExposedPorts(1025, 8025);

    @Test
    void shouldDeliverPasswordResetEmailToLocalMailpitInbox() {
        var javaMailSender = new JavaMailSenderImpl();
        javaMailSender.setHost(mailpit.getHost());
        javaMailSender.setPort(mailpit.getMappedPort(1025));
        javaMailSender.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "3000");
        javaMailSender.getJavaMailProperties().setProperty("mail.smtp.timeout", "3000");
        var passwordResetEmailSender = new SmtpPasswordResetEmailSender(
                javaMailSender, "no-reply@orders-demo.local", "http://localhost:3000/reset-password");

        passwordResetEmailSender.sendPasswordReset(
                "recipient@example.com", "test-reset-token", Instant.parse("2030-01-01T12:15:00Z"));

        String receivedEmail = RestClient.create().get()
                .uri("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + "/api/v1/message/latest/raw")
                .retrieve().body(String.class);
        assertThat(receivedEmail).contains("recipient@example.com", "no-reply@orders-demo.local",
                "http://localhost:3000/reset-password?token=test-reset-token", "2030-01-01T12:15:00Z");
    }

    @Test
    void shouldDeliverVerificationEmailToLocalMailpitInbox() {
        var javaMailSender = new JavaMailSenderImpl();
        javaMailSender.setHost(mailpit.getHost());
        javaMailSender.setPort(mailpit.getMappedPort(1025));
        javaMailSender.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "3000");
        javaMailSender.getJavaMailProperties().setProperty("mail.smtp.timeout", "3000");
        var verificationEmailSender = new SmtpEmailVerificationEmailSender(
                javaMailSender, "no-reply@orders-demo.local", "http://localhost:3000/verify-email");

        verificationEmailSender.sendEmailVerification(
                "verify@example.com", "verification-token", Instant.parse("2030-01-02T12:00:00Z"));

        String receivedEmail = RestClient.create().get()
                .uri("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + "/api/v1/message/latest/raw")
                .retrieve().body(String.class);
        assertThat(receivedEmail).contains("verify@example.com", "Verify your Orders Demo email",
                "http://localhost:3000/verify-email?token=verification-token");
    }
}
