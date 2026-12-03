package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PaymentCheckoutRequestRepository extends JpaRepository<PaymentCheckoutRequestEntity, UUID> {
}
