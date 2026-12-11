package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderResult;
import com.stripe.Stripe;
import com.stripe.exception.ApiConnectionException;

@ExtendWith(MockitoExtension.class)
class StripeCheckoutProviderGatewayTest {
    @Mock
    private StripeCheckoutService stripeCheckoutService;
    private StripeCheckoutProviderGateway checkoutGateway;

    @BeforeEach
    void setUp() {
        var stripeProperties = new StripeProperties("test-key", "test-secret", "https://current.example/success",
                "https://current.example/cancel");
        checkoutGateway = new StripeCheckoutProviderGateway(stripeCheckoutService, stripeProperties);
    }

    @Test
    void policy_WhenRequested_ShouldProvideLocalStripeConfigurationWithoutRemoteCall() {
        var checkoutPolicy = checkoutGateway.policy();

        assertThat(checkoutGateway.provider()).isEqualTo(PaymentProvider.STRIPE);
        assertThat(checkoutPolicy.apiVersion()).isEqualTo(Stripe.API_VERSION);
        assertThat(checkoutPolicy.requestVersion()).isEqualTo(1);
        assertThat(checkoutPolicy.recoveryWindow()).isEqualTo(Duration.ofHours(23));
        assertThat(checkoutPolicy.successUrl()).isEqualTo("https://current.example/success");
        verifyNoInteractions(stripeCheckoutService);
    }

    @Test
    void createCheckout_WhenRequestIsSaved_ShouldUseOriginalUrlsAndReturnGeneralResult() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var checkoutRequest = new CheckoutProviderRequest(paymentId, new BigDecimal("246.00"), Currency.MXN,
                "https://original.example/success", "https://original.example/cancel");
        var expectedStripeRequest = new StripeCheckoutRequest(paymentId, checkoutRequest.amount(), checkoutRequest.currency(),
                checkoutRequest.successUrl(), checkoutRequest.cancelUrl());
        when(stripeCheckoutService.createCheckoutSession(expectedStripeRequest))
                .thenReturn(new StripeCheckoutResponse("cs_original", "https://checkout.stripe.test/original"));

        var checkoutResult = checkoutGateway.createCheckout(checkoutRequest);

        assertThat(checkoutResult).isEqualTo(new CheckoutProviderResult("cs_original", "https://checkout.stripe.test/original"));
        verify(stripeCheckoutService).createCheckoutSession(expectedStripeRequest);
    }

    @Test
    void createCheckout_WhenStripeFails_ShouldPreserveCauseAsGeneralProviderFailure() throws Exception {
        var checkoutRequest = new CheckoutProviderRequest(UUID.randomUUID(), new BigDecimal("246.00"), Currency.MXN,
                "https://original.example/success", "https://original.example/cancel");
        var stripeFailure = new ApiConnectionException("Stripe timed out.");
        when(stripeCheckoutService.createCheckoutSession(new StripeCheckoutRequest(checkoutRequest.paymentAttemptId(),
                checkoutRequest.amount(), checkoutRequest.currency(), checkoutRequest.successUrl(), checkoutRequest.cancelUrl())))
                .thenThrow(stripeFailure);

        Throwable checkoutFailure = catchThrowable(() -> checkoutGateway.createCheckout(checkoutRequest));

        assertThat(checkoutFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Payment checkout could not be initialized. Retry with the same idempotency key.")
                .hasCause(stripeFailure);
    }

    @Test
    void createCheckout_WhenSavedUrlsAreAbsent_ShouldRejectInsteadOfUsingCurrentConfiguration() {
        var checkoutRequest = new CheckoutProviderRequest(UUID.randomUUID(), new BigDecimal("246.00"), Currency.MXN, null, null);

        Throwable checkoutFailure = catchThrowable(() -> checkoutGateway.createCheckout(checkoutRequest));

        assertThat(checkoutFailure).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Original checkout return URLs are required.");
        verifyNoInteractions(stripeCheckoutService);
    }

    @Test
    void createCheckout_WhenTransactionIsActive_ShouldRejectBeforeCallingProvider() {
        var checkoutRequest = new CheckoutProviderRequest(UUID.randomUUID(), new BigDecimal("246.00"), Currency.MXN,
                "https://original.example/success", "https://original.example/cancel");
        boolean previousTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable checkoutFailure = catchThrowable(() -> checkoutGateway.createCheckout(checkoutRequest));

            assertThat(checkoutFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Provider checkout must run outside a database transaction.");
            verifyNoInteractions(stripeCheckoutService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(previousTransactionState);
        }
    }
}
