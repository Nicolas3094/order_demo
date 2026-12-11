package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.stripe.StripeClient;
import com.stripe.exception.InvalidRequestException;

@SpringJUnitConfig(StripeHttpTestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StripeCheckoutProviderGatewayIntegrationTest {
    @Autowired
    private StripeHttpStub stripeStub;
    @Autowired
    private StripeClient stripeClient;
    private StripeCheckoutProviderGateway checkoutGateway;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        var currentProperties = new StripeProperties("test-key", "test-secret",
                "https://current.example/success", "https://current.example/cancel");
        var stripeService = new StripeCheckoutService(stripeClient, currentProperties, new StripeAmountConverter());
        checkoutGateway = new StripeCheckoutProviderGateway(stripeService, currentProperties);
    }

    @Test
    void shouldReplayOriginalRequestThroughSdkWithSameKeyAndReturnGeneralResult() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var checkoutRequest = new CheckoutProviderRequest(paymentId, new BigDecimal("247.35"), Currency.MXN,
                "https://original.example/success", "https://original.example/cancel");
        stripeStub.respondTo("POST", "/v1/checkout/sessions", 200,
                "{\"id\":\"cs_gateway\",\"object\":\"checkout.session\",\"url\":\"https://checkout.stripe.test/gateway\"}");

        var firstCheckout = checkoutGateway.createCheckout(checkoutRequest);
        var repeatedCheckout = checkoutGateway.createCheckout(checkoutRequest);

        assertThat(firstCheckout.providerCheckoutId()).isEqualTo("cs_gateway");
        assertThat(repeatedCheckout).isEqualTo(firstCheckout);
        var firstRequest = stripeStub.awaitRequest();
        var repeatedRequest = stripeStub.awaitRequest();
        assertThat(firstRequest.idempotencyKey()).isEqualTo("checkout-session:" + paymentId);
        assertThat(repeatedRequest.idempotencyKey()).isEqualTo(firstRequest.idempotencyKey());
        assertThat(repeatedRequest.form()).isEqualTo(firstRequest.form())
                .containsEntry("success_url", checkoutRequest.successUrl())
                .containsEntry("cancel_url", checkoutRequest.cancelUrl())
                .containsEntry("line_items[0][price_data][unit_amount]", "24735")
                .containsEntry("metadata[paymentAttemptId]", paymentId.toString());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldTranslateStripeFailureWithoutReturningAnUnconfirmedCheckout() {
        var checkoutRequest = new CheckoutProviderRequest(UUID.randomUUID(), new BigDecimal("247.35"), Currency.MXN,
                "https://original.example/success", "https://original.example/cancel");
        stripeStub.respondTo("POST", "/v1/checkout/sessions", 400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Invalid checkout\"}}");

        Throwable checkoutFailure = catchThrowable(() -> checkoutGateway.createCheckout(checkoutRequest));

        assertThat(checkoutFailure).isInstanceOf(PaymentProviderException.class).hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest ->
                assertThat(stripeRequest.method()).isEqualTo("POST"));
    }
}
