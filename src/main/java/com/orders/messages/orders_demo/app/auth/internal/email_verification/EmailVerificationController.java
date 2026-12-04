package com.orders.messages.orders_demo.app.auth.internal.email_verification;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.api.VerifyEmailRequest;

import com.orders.messages.orders_demo.app.auth.internal.security.AuthAttemptLimiter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/auth")
public class EmailVerificationController {
    private final EmailVerificationService emailVerificationService;
    private final AuthAttemptLimiter authAttemptLimiter;

    public EmailVerificationController(EmailVerificationService emailVerificationService,
            AuthAttemptLimiter authAttemptLimiter) {
        this.emailVerificationService = emailVerificationService;
        this.authAttemptLimiter = authAttemptLimiter;
    }

    @PostMapping("/verify-email")
    public ResponseEntity<Void> verifyEmail(@Valid @RequestBody VerifyEmailRequest verifyEmailRequest,
            HttpServletRequest httpRequest) {
        authAttemptLimiter.checkEmailVerificationToken(httpRequest.getRemoteAddr());
        emailVerificationService.verifyEmail(verifyEmailRequest.token());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/resend-verification")
    public ResponseEntity<Void> resendVerification(@AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        authAttemptLimiter.checkVerificationResend(authenticatedUser.accountId());
        emailVerificationService.resendVerification(authenticatedUser.accountId());
        return ResponseEntity.accepted().build();
    }
}
