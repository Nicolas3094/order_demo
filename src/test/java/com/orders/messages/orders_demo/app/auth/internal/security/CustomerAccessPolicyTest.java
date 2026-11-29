package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;

class CustomerAccessPolicyTest {
    private final CustomerAccessPolicy customerAccessPolicy = new CustomerAccessPolicy();

    @Test
    void requireOwnerOrAdmin_WhenCustomerOwnsResource_ShouldAllowAccess() {
        UUID customerId = UUID.randomUUID();
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), customerId, "owner@example.com", UserRole.CUSTOMER);

        assertThatCode(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, customerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwnerOrAdmin_WhenAdministratorDoesNotOwnResource_ShouldAllowAccess() {
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "admin@example.com", UserRole.ADMIN);
        UUID anotherCustomerId = UUID.randomUUID();

        assertThatCode(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedAdmin, anotherCustomerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwnerOrAdmin_WhenCustomerDoesNotOwnResource_ShouldRejectAccess() {
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "other@example.com", UserRole.CUSTOMER);
        UUID anotherCustomerId = UUID.randomUUID();

        assertThatThrownBy(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, anotherCustomerId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwnerOrAdmin_WhenOnlyAccountIdMatchesCustomerId_ShouldRejectAccess() {
        UUID accountId = UUID.randomUUID();
        var authenticatedUser = new AuthenticatedUser(
                accountId, UUID.randomUUID(), "other@example.com", UserRole.CUSTOMER);

        assertThatThrownBy(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, accountId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwner_WhenCustomerOwnsResource_ShouldAllowAccess() {
        UUID customerId = UUID.randomUUID();
        var authenticatedOwner = new AuthenticatedUser(
                UUID.randomUUID(), customerId, "owner@example.com", UserRole.CUSTOMER);

        assertThatCode(() -> customerAccessPolicy.requireOwner(authenticatedOwner, customerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwner_WhenAnotherCustomerRequestsResource_ShouldRejectAccess() {
        var authenticatedCustomer = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "other@example.com", UserRole.CUSTOMER);
        UUID ownerCustomerId = UUID.randomUUID();

        assertThatThrownBy(() -> customerAccessPolicy.requireOwner(authenticatedCustomer, ownerCustomerId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwner_WhenAdministratorDoesNotOwnResource_ShouldRejectAccess() {
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "admin@example.com", UserRole.ADMIN);
        UUID ownerCustomerId = UUID.randomUUID();

        assertThatThrownBy(() -> customerAccessPolicy.requireOwner(authenticatedAdmin, ownerCustomerId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwner_WhenAdministratorOwnsResource_ShouldAllowAccess() {
        UUID customerId = UUID.randomUUID();
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), customerId, "admin@example.com", UserRole.ADMIN);

        assertThatCode(() -> customerAccessPolicy.requireOwner(authenticatedAdmin, customerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwner_WhenOnlyAccountIdMatchesCustomerId_ShouldRejectAccess() {
        UUID accountId = UUID.randomUUID();
        var authenticatedCustomer = new AuthenticatedUser(
                accountId, UUID.randomUUID(), "customer@example.com", UserRole.CUSTOMER);

        assertThatThrownBy(() -> customerAccessPolicy.requireOwner(authenticatedCustomer, accountId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }
}
