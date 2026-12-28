package com.orders.messages.orders_demo.app.order.api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record OrderItemChangeQuantityRequest(
        @NotNull(message = "Order item quantity must not be null.") @Positive(message = "Quantity must be positive.") Long quantity) {

}
