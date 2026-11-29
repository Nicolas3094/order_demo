package com.orders.messages.orders_demo.app.auth.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ResetPasswordRequest(
        @NotBlank(message = "Password reset token is required.")
        @Size(max = 256, message = "Password reset token must not exceed 256 characters.") String token,
        @NotBlank(message = "New password is required.")
        @Size(min = 12, max = 128, message = "New password must contain between 12 and 128 characters.")
        String newPassword) {
}
