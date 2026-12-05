package com.orders.messages.orders_demo.app.payment.api;

/** Business reason copied into the original refund request. */
public enum RefundReason {
    DUPLICATE,
    FRAUDULENT,
    REQUESTED_BY_CUSTOMER;
}
