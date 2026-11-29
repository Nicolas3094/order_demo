package com.orders.messages.orders_demo.app.auth.api;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ForgotPasswordRequest(
        @NotBlank(message = "User email is required.")
        @Email(message = "Must be a well-formed email address.")
        @Size(max = 255, message = "Email must not exceed 255 characters.") String email) {
}
