package com.orders.messages.orders_demo.app.payment.internal.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

@ExtendWith(MockitoExtension.class)
class CheckoutProviderGatewayResolverTest {
    @Mock
    private CheckoutProviderGateway stripeGateway;
    @Mock
    private CheckoutProviderGateway paypalGateway;

    @Test
    void resolve_WhenSeveralProvidersExist_ShouldChooseMatchingGateway() {
        var gatewayResolver = new CheckoutProviderGatewayResolver(List.of(stripeGateway, paypalGateway));
        when(stripeGateway.provider()).thenReturn(PaymentProvider.STRIPE);
        when(paypalGateway.provider()).thenReturn(PaymentProvider.PAYPAL);

        var checkoutGateway = gatewayResolver.resolve(PaymentProvider.PAYPAL);

        assertThat(checkoutGateway).isSameAs(paypalGateway);
    }

    @Test
    void resolve_WhenProviderHasNoGateway_ShouldReject() {
        var gatewayResolver = new CheckoutProviderGatewayResolver(List.of());

        Throwable resolutionFailure = catchThrowable(() -> gatewayResolver.resolve(PaymentProvider.PAYPAL));

        assertThat(resolutionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Checkout provider is not supported: PAYPAL");
    }

    @Test
    void find_WhenProviderHasNoGateway_ShouldReturnEmptyForRecovery() {
        var gatewayResolver = new CheckoutProviderGatewayResolver(List.of());

        var checkoutGateway = gatewayResolver.find(PaymentProvider.PAYPAL);

        assertThat(checkoutGateway).isEmpty();
    }
}
