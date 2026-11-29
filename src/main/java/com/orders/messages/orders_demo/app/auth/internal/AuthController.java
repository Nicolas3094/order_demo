package com.orders.messages.orders_demo.app.auth.internal;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.api.ChangePasswordRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginRequest;
import com.orders.messages.orders_demo.app.auth.api.LoginResponse;
import com.orders.messages.orders_demo.app.auth.api.RegisterRequest;
import com.orders.messages.orders_demo.app.auth.api.UserAccountResponse;

import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;

import com.orders.messages.orders_demo.app.auth.internal.security.AuthAttemptLimiter;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;
    private final AuthAttemptLimiter authAttemptLimiter;

    public AuthController(AuthService authService, AuthAttemptLimiter authAttemptLimiter) {
        this.authService = authService;
        this.authAttemptLimiter = authAttemptLimiter;
    }

    /** Revokes the current Bearer token without affecting other sessions. */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@RequestHeader(HttpHeaders.AUTHORIZATION) String authorizationHeader) {
        // The Bearer filter validates this header before the controller is reached.
        String rawToken = authorizationHeader.substring(7);
        authService.logout(rawToken);
        return ResponseEntity.noContent().build();
    }

    /** Revokes every token belonging to the authenticated account. */
    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutAll(@AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        authService.logoutAll(authenticatedUser.accountId());
        return ResponseEntity.noContent().build();
    }

    /** Changes the authenticated account's password and closes all its sessions. */
    @PatchMapping("/password")
    public ResponseEntity<Void> changePassword(
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser,
            @Valid @RequestBody ChangePasswordRequest changePasswordRequest) {
        authService.changePassword(authenticatedUser.accountId(), changePasswordRequest);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/register")
    public ResponseEntity<UserAccountResponse> register(
            @Valid @RequestBody RegisterRequest request, HttpServletRequest httpRequest) {
        authAttemptLimiter.checkRegistration(httpRequest.getRemoteAddr());
        return ResponseEntity.status(HttpStatus.CREATED).body(authService.register(request));
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(
            @Valid @RequestBody LoginRequest loginRequest, HttpServletRequest httpRequest) {
        var loginResponse = authAttemptLimiter.executeLogin(loginRequest.email(), httpRequest.getRemoteAddr(),
                () -> authService.login(loginRequest));
        return ResponseEntity.ok(loginResponse);
    }

}
