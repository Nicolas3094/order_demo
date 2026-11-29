package com.orders.messages.orders_demo.app.auth.internal.mail;

import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class SmtpPasswordResetEmailSender implements PasswordResetEmailSender {
    private final JavaMailSender javaMailSender;
    private final String senderAddress;
    private final String resetPasswordUrl;

    public SmtpPasswordResetEmailSender(JavaMailSender javaMailSender,
            @Value("${app.auth.password-reset.from}") String senderAddress,
            @Value("${app.auth.password-reset.url}") String resetPasswordUrl) {
        this.javaMailSender = javaMailSender;
        this.senderAddress = senderAddress;
        this.resetPasswordUrl = resetPasswordUrl;
    }

    @Override
    public void sendPasswordReset(String email, String rawToken, Instant expiresAt) {
        String resetLink = UriComponentsBuilder.fromUriString(resetPasswordUrl)
                .queryParam("token", rawToken).build().encode().toUriString();
        var passwordResetMessage = new SimpleMailMessage();
        passwordResetMessage.setFrom(senderAddress);
        passwordResetMessage.setTo(email);
        passwordResetMessage.setSubject("Reset your Orders Demo password");
        passwordResetMessage.setText("Use this link to reset your password:\n" + resetLink
                + "\n\nThis link expires at " + expiresAt + " and can only be used once."
                + "\nIf you did not request this change, ignore this email.");
        javaMailSender.send(passwordResetMessage);
    }
}
