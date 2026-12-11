package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.util.List;

import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

@Component
public class RefundProviderGatewayResolver {

    private final List<RefundProviderGateway> gateways;

    public RefundProviderGatewayResolver(List<RefundProviderGateway> gateways) {
        this.gateways = gateways;
    }

    public RefundProviderGateway resolve(PaymentProvider provider) {
        return gateways.stream()
                .filter(gateway -> gateway.provider() == provider)
                .findFirst()
                .orElseThrow(() -> new InvalidPaymentStateException("Refund provider is not supported: " + provider));
    }
}