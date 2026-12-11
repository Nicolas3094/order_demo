package com.orders.messages.orders_demo.app.order.api;

import java.util.List;
import java.util.UUID;

import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;

/**
 * Internal API for order management.
 */
public interface OrderInternalApi {

    /**
     * Validates that the order with the specified identifier exists.
     *
     * @param orderId the order identifier.
     * @throws OrderNotFoundException if the order does not exist.
     */
    void validateOrderExists(UUID orderId);

    /**
     * Retrieves the order data for the specified order identifier.
     *
     * @param orderId the order identifier.
     * @return the order data.
     * @throws OrderNotFoundException if the order does not exist.
     */
    void validateCanReceivePayment(UUID id);

    /**
     * Retrieves the order response for the specified order identifier.
     *
     * @param id the order identifier.
     * @return the order response.
     * @throws OrderNotFoundException if the order does not exist.
     */
    OrderResponse getOrderById(UUID id);

    /**
     * Marks the order with the specified identifier as paid.
     *
     * @param id the order identifier.
     * @throws OrderNotFoundException if the order does not exist.
     */
    void markAsPaid(UUID id);

    void markAsPending(UUID orderId);

    /**
     * Marks the order with the specified identifier as payment in progress.
     *
     * @param orderId the order identifier.
     * @throws OrderNotFoundException if the order does not exist.
     */
    void markAsPaymentInProgress(UUID orderId);

    /**
     * Marks the order with the specified identifier as payment in refunded.
     *
     * @param orderId the order identifier.
     * @throws OrderNotFoundException if the order does not exist.
     */
    void markAsRefunded(UUID orderId);

    void restorePaidAfterRefundFailure(UUID orderId);

    /**
     * Retrieves the order data for payment processing.
     *
     * @param orderId the order identifier.
     * @return the order data.
     * @throws OrderNotFoundException if the order does not exist.
     */
    OrderData getOrderDataForPayment(UUID orderId);

    List<OrderItemResponse> getAllOrderItemsFromOrder(UUID orderId);

}