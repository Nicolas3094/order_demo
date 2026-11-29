package com.orders.messages.orders_demo.app.auth.api;

import java.time.Instant;
import java.util.UUID;

import com.orders.messages.orders_demo.app.auth.internal.UserRole;

public record LoginResponse(
        UUID customerId,
        String email,
        UserRole role,
        String accessToken,
        String tokenType,
        Instant expiresAt,
        boolean emailVerified) {
}
