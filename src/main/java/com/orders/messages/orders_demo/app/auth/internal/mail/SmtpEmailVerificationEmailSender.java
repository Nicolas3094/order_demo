package com.orders.messages.orders_demo.app.auth.internal.mail;

import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class SmtpEmailVerificationEmailSender implements EmailVerificationEmailSender {
    private final JavaMailSender javaMailSender;
    private final String senderAddress;
    private final String verifyEmailUrl;

    public SmtpEmailVerificationEmailSender(JavaMailSender javaMailSender,
            @Value("${app.auth.email-verification.from}") String senderAddress,
            @Value("${app.auth.email-verification.url}") String verifyEmailUrl) {
        this.javaMailSender = javaMailSender;
        this.senderAddress = senderAddress;
        this.verifyEmailUrl = verifyEmailUrl;
    }

    @Override
    public void sendEmailVerification(String email, String rawToken, Instant expiresAt) {
        String verificationLink = UriComponentsBuilder.fromUriString(verifyEmailUrl)
                .queryParam("token", rawToken).build().encode().toUriString();
        var verificationMessage = new SimpleMailMessage();
        verificationMessage.setFrom(senderAddress);
        verificationMessage.setTo(email);
        verificationMessage.setSubject("Verify your Orders Demo email");
        verificationMessage.setText("Use this link to verify your email:\n" + verificationLink
                + "\n\nThis link expires at " + expiresAt + " and can only be used once."
                + "\nIf you did not create this account, ignore this email.");
        javaMailSender.send(verificationMessage);
    }
}
