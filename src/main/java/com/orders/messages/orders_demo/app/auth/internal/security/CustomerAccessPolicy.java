package com.orders.messages.orders_demo.app.auth.internal.security;

import java.util.UUID;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;

@Component
public class CustomerAccessPolicy {
    public void requireVerifiedEmail(AuthenticatedUser authenticatedUser) {
        if (!authenticatedUser.emailVerified()) {
            throw new AccessDeniedException("Verify your email before creating orders or starting payments.");
        }
    }

    public void requireOwnerOrAdmin(AuthenticatedUser authenticatedUser, UUID customerId) {
        if (authenticatedUser.role().equals(UserRole.ADMIN) || authenticatedUser.customerId().equals(customerId)) {
            return;
        }

        throw new AccessDeniedException("You do not have permission to access this customer's resources.");

    }

    public void requireOwner(AuthenticatedUser authenticatedUser, UUID customerId) {
        if (authenticatedUser.customerId().equals(customerId)) {
            return;
        }

        throw new AccessDeniedException("You do not have permission to access this customer's resources.");

    }
}
