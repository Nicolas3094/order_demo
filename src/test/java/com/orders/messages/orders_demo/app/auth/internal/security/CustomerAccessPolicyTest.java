package com.orders.messages.orders_demo.app.auth.internal.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.security.access.AccessDeniedException;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.UserRole;

class CustomerAccessPolicyTest {
    private final CustomerAccessPolicy customerAccessPolicy = new CustomerAccessPolicy();

    @Test
    void requireOwnerOrAdmin_WhenCustomerOwnsResource_ShouldAllowAccess() {
        UUID customerId = UUID.randomUUID();
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), customerId, "owner@example.com", UserRole.CUSTOMER, true);

        assertThatCode(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, customerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwnerOrAdmin_WhenAdministratorDoesNotOwnResource_ShouldAllowAccess() {
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "admin@example.com", UserRole.ADMIN, true);
        UUID anotherCustomerId = UUID.randomUUID();

        assertThatCode(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedAdmin, anotherCustomerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwnerOrAdmin_WhenCustomerDoesNotOwnResource_ShouldRejectAccess() {
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "other@example.com", UserRole.CUSTOMER, true);
        UUID anotherCustomerId = UUID.randomUUID();

        assertThatThrownBy(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, anotherCustomerId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwnerOrAdmin_WhenOnlyAccountIdMatchesCustomerId_ShouldRejectAccess() {
        UUID accountId = UUID.randomUUID();
        var authenticatedUser = new AuthenticatedUser(
                accountId, UUID.randomUUID(), "other@example.com", UserRole.CUSTOMER, true);

        assertThatThrownBy(() -> customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, accountId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwner_WhenCustomerOwnsResource_ShouldAllowAccess() {
        UUID customerId = UUID.randomUUID();
        var authenticatedOwner = new AuthenticatedUser(
                UUID.randomUUID(), customerId, "owner@example.com", UserRole.CUSTOMER, true);

        assertThatCode(() -> customerAccessPolicy.requireOwner(authenticatedOwner, customerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwner_WhenAnotherCustomerRequestsResource_ShouldRejectAccess() {
        var authenticatedCustomer = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "other@example.com", UserRole.CUSTOMER, true);
        UUID ownerCustomerId = UUID.randomUUID();

        assertThatThrownBy(() -> customerAccessPolicy.requireOwner(authenticatedCustomer, ownerCustomerId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwner_WhenAdministratorDoesNotOwnResource_ShouldRejectAccess() {
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "admin@example.com", UserRole.ADMIN, true);
        UUID ownerCustomerId = UUID.randomUUID();

        assertThatThrownBy(() -> customerAccessPolicy.requireOwner(authenticatedAdmin, ownerCustomerId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @Test
    void requireOwner_WhenAdministratorOwnsResource_ShouldAllowAccess() {
        UUID customerId = UUID.randomUUID();
        var authenticatedAdmin = new AuthenticatedUser(
                UUID.randomUUID(), customerId, "admin@example.com", UserRole.ADMIN, true);

        assertThatCode(() -> customerAccessPolicy.requireOwner(authenticatedAdmin, customerId))
                .doesNotThrowAnyException();
    }

    @Test
    void requireOwner_WhenOnlyAccountIdMatchesCustomerId_ShouldRejectAccess() {
        UUID accountId = UUID.randomUUID();
        var authenticatedCustomer = new AuthenticatedUser(
                accountId, UUID.randomUUID(), "customer@example.com", UserRole.CUSTOMER, true);

        assertThatThrownBy(() -> customerAccessPolicy.requireOwner(authenticatedCustomer, accountId))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("You do not have permission to access this customer's resources.");
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void requireVerifiedEmail_WhenEmailIsUnverified_ShouldRejectRegardlessOfRole(UserRole userRole) {
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "account@example.com", userRole, false);

        assertThatThrownBy(() -> customerAccessPolicy.requireVerifiedEmail(authenticatedUser))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("Verify your email before creating orders or starting payments.");
    }

    @ParameterizedTest
    @EnumSource(UserRole.class)
    void requireVerifiedEmail_WhenEmailIsVerified_ShouldAllowRegardlessOfRole(UserRole userRole) {
        var authenticatedUser = new AuthenticatedUser(
                UUID.randomUUID(), UUID.randomUUID(), "account@example.com", userRole, true);

        assertThatCode(() -> customerAccessPolicy.requireVerifiedEmail(authenticatedUser)).doesNotThrowAnyException();
    }
}
