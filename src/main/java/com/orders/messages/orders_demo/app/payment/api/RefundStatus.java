package com.orders.messages.orders_demo.app.payment.api;

public enum RefundStatus {
    CREATED,
    PENDING,
    SUCCEEDED,
    FAILED,
    REQUIRES_ACTION,
    CANCELLED;
}
