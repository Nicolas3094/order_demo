package com.orders.messages.orders_demo.app.payment.internal.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;

@ExtendWith(MockitoExtension.class)
class CancelProviderGatewayResolverTest {
    @Mock
    private CancelProviderGateway stripeGateway;
    @Mock
    private CancelProviderGateway paypalGateway;

    @Test
    void resolve_WhenSeveralGatewaysExist_ShouldSelectMatchingProvider() {
        var gatewayResolver = new CancelProviderGatewayResolver(List.of(stripeGateway, paypalGateway));
        when(stripeGateway.provider()).thenReturn(PaymentProvider.STRIPE);
        when(paypalGateway.provider()).thenReturn(PaymentProvider.PAYPAL);

        var selectedGateway = gatewayResolver.resolve(PaymentProvider.PAYPAL);

        assertThat(selectedGateway).isSameAs(paypalGateway);
    }

    @Test
    void resolve_WhenStripeIsSupported_ShouldReturnStripeGateway() {
        var gatewayResolver = new CancelProviderGatewayResolver(List.of(stripeGateway));
        when(stripeGateway.provider()).thenReturn(PaymentProvider.STRIPE);

        var selectedGateway = gatewayResolver.resolve(PaymentProvider.STRIPE);

        assertThat(selectedGateway).isSameAs(stripeGateway);
    }

    @Test
    void resolve_WhenProviderIsNotSupported_ShouldRejectWithoutUsingAnotherGateway() {
        var gatewayResolver = new CancelProviderGatewayResolver(List.of(stripeGateway));
        when(stripeGateway.provider()).thenReturn(PaymentProvider.STRIPE);

        Throwable resolutionFailure = catchThrowable(() -> gatewayResolver.resolve(PaymentProvider.PAYPAL));

        assertThat(resolutionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Cancel provider is not supported: PAYPAL");
    }

    @ParameterizedTest
    @EnumSource(PaymentProvider.class)
    void resolve_WhenNoGatewaysExist_ShouldReject(PaymentProvider paymentProvider) {
        var gatewayResolver = new CancelProviderGatewayResolver(List.of());

        Throwable resolutionFailure = catchThrowable(() -> gatewayResolver.resolve(paymentProvider));

        assertThat(resolutionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Cancel provider is not supported: " + paymentProvider);
    }
}
