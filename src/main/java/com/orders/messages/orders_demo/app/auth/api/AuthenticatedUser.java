package com.orders.messages.orders_demo.app.auth.api;

import java.util.UUID;

import com.orders.messages.orders_demo.app.auth.internal.UserRole;

public record AuthenticatedUser(
        UUID accountId,
        UUID customerId,
        String email,
        UserRole role,
        boolean emailVerified) {
}