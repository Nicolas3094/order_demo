package com.orders.messages.orders_demo.app.payment.internal.provider;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;

public interface CancelProviderGateway {
    PaymentProvider provider();

    void cancelRequest(CancelProviderRequest cancelProviderGateway);

}
