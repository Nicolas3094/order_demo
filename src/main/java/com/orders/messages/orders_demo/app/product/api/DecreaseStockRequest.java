package com.orders.messages.orders_demo.app.product.api;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/**
 * Request payload used to decrease the stock of a product.
 *
 * @param quantity the quantity to decrease the stock by.
 */
public record DecreaseStockRequest(
        @NotNull(message = "Stock must not be null.") @Positive(message = "Stock change must be a positive value.") Long quantity) {

}
