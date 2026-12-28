package com.orders.messages.orders_demo.app.order.api;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record CreateOrderItemRequest(
        @NotBlank(message = "Order item must have SKU.") String sku,
        @NotNull(message = "Order item quantity must not be null.") @Positive(message = "Order item quantity must be positive.") Long quantity) {

}
