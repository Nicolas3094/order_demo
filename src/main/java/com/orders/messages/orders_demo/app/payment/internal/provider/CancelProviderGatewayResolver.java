package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.util.List;

import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

@Component
public class CancelProviderGatewayResolver {

    private final List<CancelProviderGateway> gateways;

    public CancelProviderGatewayResolver(List<CancelProviderGateway> gateways) {
        this.gateways = gateways;
    }

    public CancelProviderGateway resolve(PaymentProvider provider) {
        return gateways.stream()
                .filter(gateway -> gateway.provider() == provider)
                .findFirst()
                .orElseThrow(() -> new InvalidPaymentStateException("Cancel provider is not supported: " + provider));
    }
}