package com.orders.messages.orders_demo.app.payment.internal.provider;

import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

/** Selects the checkout adapter for a payment provider. */
@Component
public class CheckoutProviderGatewayResolver {
    private final List<CheckoutProviderGateway> gateways;

    public CheckoutProviderGatewayResolver(List<CheckoutProviderGateway> gateways) {
        this.gateways = List.copyOf(gateways);
    }

    public Optional<CheckoutProviderGateway> find(PaymentProvider provider) {
        return gateways.stream().filter(gateway -> gateway.provider() == provider).findFirst();
    }

    public CheckoutProviderGateway resolve(PaymentProvider provider) {
        return find(provider).orElseThrow(() -> new InvalidPaymentStateException(
                "Checkout provider is not supported: " + provider));
    }
}
