package com.orders.messages.orders_demo.app.order.api;

import jakarta.validation.constraints.Positive;

public record OrderItemChangeQuantityRequest(
        @Positive(message = "Quantity must be positive.") Long quantity) {

}
