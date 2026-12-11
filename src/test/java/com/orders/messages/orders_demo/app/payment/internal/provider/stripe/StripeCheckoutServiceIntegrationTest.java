package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;
import com.stripe.StripeClient;
import com.stripe.exception.InvalidRequestException;

/** Exercises the real Stripe SDK against a local HTTP stub, without private keys or external calls. */
@SpringJUnitConfig(StripeHttpTestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StripeCheckoutServiceIntegrationTest {
    private static final String SUCCESS_URL = "http://localhost:3000/checkout/success";
    private static final String CANCEL_URL = "http://localhost:3000/checkout/cancel";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/local";

    @Autowired
    private StripeHttpStub stripeStub;
    @Autowired
    private StripeClient stripeClient;
    private StripeCheckoutService stripeCheckoutService;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        stripeStub.respondTo("POST", "/v1/checkout/sessions", 200, """
                {"id":"cs_test_local","object":"checkout.session","url":"https://checkout.stripe.test/local"}
                """);
        stripeCheckoutService = new StripeCheckoutService(stripeClient,
                new StripeProperties("sk_test_local_http_stub", "whsec_test_local", SUCCESS_URL, CANCEL_URL),
                new StripeAmountConverter());
    }

    @Test
    void shouldSendConvertedTotalAndCorrelationThroughRealSdkAndReturnHostedSession() throws Exception {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("247.35"),
                Currency.EUR);

        var stripeCheckoutResponse = stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest);

        var receivedRequest = stripeStub.awaitRequest();
        assertThat(receivedRequest.method()).isEqualTo("POST");
        assertThat(receivedRequest.path()).isEqualTo("/v1/checkout/sessions");
        assertThat(receivedRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(receivedRequest.idempotencyKey())
                .isEqualTo("checkout-session:" + stripeCheckoutRequest.paymentAttemptId());
        assertThat(receivedRequest.form())
                .containsEntry("mode", "payment")
                .containsEntry("success_url", SUCCESS_URL)
                .containsEntry("cancel_url", CANCEL_URL)
                .containsEntry("client_reference_id", stripeCheckoutRequest.paymentAttemptId().toString())
                .containsEntry("metadata[paymentAttemptId]", stripeCheckoutRequest.paymentAttemptId().toString())
                .containsEntry("payment_intent_data[metadata][paymentAttemptId]",
                        stripeCheckoutRequest.paymentAttemptId().toString())
                .containsEntry("line_items[0][quantity]", "1")
                .containsEntry("line_items[0][price_data][currency]", "eur")
                .containsEntry("line_items[0][price_data][unit_amount]", "24735");
        assertThat(stripeCheckoutResponse.sessionId()).isEqualTo("cs_test_local");
        assertThat(stripeCheckoutResponse.checkoutUrl()).isEqualTo(CHECKOUT_URL);
    }

    @Test
    void shouldReuseSameExternalKeyAndParametersWhenSameAttemptIsSubmittedAgain() throws Exception {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"),
                Currency.MXN);

        stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest);
        stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest);

        var firstRequest = stripeStub.awaitRequest();
        var repeatedRequest = stripeStub.awaitRequest();
        assertThat(repeatedRequest.idempotencyKey()).isEqualTo(firstRequest.idempotencyKey());
        assertThat(repeatedRequest.form()).isEqualTo(firstRequest.form());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateProviderRejectionWithoutRetryingOrReturningCheckout() throws Exception {
        stripeStub.respondTo("POST", "/v1/checkout/sessions", 400, """
                {"error":{"type":"invalid_request_error","message":"Unsupported currency.","param":"currency"}}
                """);
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"),
                Currency.USD);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOfSatisfying(InvalidRequestException.class, providerFailure -> {
                    assertThat(providerFailure.getStatusCode()).isEqualTo(400);
                    assertThat(providerFailure.getParam()).isEqualTo("currency");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey())
                .isEqualTo("checkout-session:" + stripeCheckoutRequest.paymentAttemptId());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

}
