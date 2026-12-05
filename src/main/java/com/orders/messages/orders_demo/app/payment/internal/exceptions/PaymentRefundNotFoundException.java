package com.orders.messages.orders_demo.app.payment.internal.exceptions;

public class PaymentRefundNotFoundException extends InvalidPaymentStateException {

    public PaymentRefundNotFoundException() {
        super("Payment refund not found.");
    }

}
