package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.util.UUID;

public record CancelProviderRequest(
        UUID paymentId,
        String providerCheckoutId) {

}
