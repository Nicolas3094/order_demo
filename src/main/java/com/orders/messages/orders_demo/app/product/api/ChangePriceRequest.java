package com.orders.messages.orders_demo.app.product.api;

import java.math.BigDecimal;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * Request payload used to change the price of a product.
 *
 * @param price the new price of the product.
 */
public record ChangePriceRequest(
        @NotNull(message = "Product price must not be null.") @Positive(message = "Price must be a positive value.") BigDecimal price) {

}
