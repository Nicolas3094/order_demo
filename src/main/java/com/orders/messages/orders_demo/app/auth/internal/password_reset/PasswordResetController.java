package com.orders.messages.orders_demo.app.auth.internal.password_reset;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.ForgotPasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.ResetPasswordRequest;

import com.orders.messages.orders_demo.app.auth.internal.security.AuthAttemptLimiter;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/auth")
public class PasswordResetController {
    private final PasswordResetService passwordResetService;
    private final AuthAttemptLimiter authAttemptLimiter;

    public PasswordResetController(PasswordResetService passwordResetService, AuthAttemptLimiter authAttemptLimiter) {
        this.passwordResetService = passwordResetService;
        this.authAttemptLimiter = authAttemptLimiter;
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<Void> forgotPassword(@Valid @RequestBody ForgotPasswordRequest forgotPasswordRequest,
            HttpServletRequest httpRequest) {
        authAttemptLimiter.checkPasswordRecovery(forgotPasswordRequest.email(), httpRequest.getRemoteAddr());
        passwordResetService.requestPasswordReset(forgotPasswordRequest.email());
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/reset-password")
    public ResponseEntity<Void> resetPassword(@Valid @RequestBody ResetPasswordRequest resetPasswordRequest,
            HttpServletRequest httpRequest) {
        authAttemptLimiter.checkPasswordResetToken(httpRequest.getRemoteAddr());
        passwordResetService.resetPassword(resetPasswordRequest);
        return ResponseEntity.noContent().build();
    }
}
