package com.orders.messages.orders_demo.app.auth.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Current credentials and the new password for the authenticated account. */
public record ChangePasswordRequest(
        @NotBlank(message = "Current password is required.")
        @Size(min = 12, max = 128, message = "Current password must contain between 12 and 128 characters.")
        String currentPassword,
        @NotBlank(message = "New password is required.")
        @Size(min = 12, max = 128, message = "New password must contain between 12 and 128 characters.")
        String newPassword) {
}
