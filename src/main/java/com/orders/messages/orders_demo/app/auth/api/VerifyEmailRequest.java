package com.orders.messages.orders_demo.app.auth.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record VerifyEmailRequest(
        @NotBlank(message = "Email verification token is required.")
        @Size(max = 256, message = "Email verification token must not exceed 256 characters.") String token) {
}
