package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import com.orders.messages.orders_demo.app.StripeTestBase;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.stripe.exception.InvalidRequestException;

/** Exercises the real Stripe SDK against a local HTTP stub, without private keys or external calls. */
class StripeCheckoutServiceIntegrationTest extends StripeTestBase {

    @Test
    void shouldSendConvertedTotalAndCorrelationThroughRealSdkAndReturnHostedSession() throws Exception {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("247.35"),
                Currency.EUR);

        var stripeCheckoutResponse = stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest);

        var receivedRequest = awaitStripeRequest();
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

        var firstRequest = awaitStripeRequest();
        var repeatedRequest = awaitStripeRequest();
        assertThat(repeatedRequest.idempotencyKey()).isEqualTo(firstRequest.idempotencyKey());
        assertThat(repeatedRequest.form()).isEqualTo(firstRequest.form());
        assertThat(receivedRequests).isEmpty();
    }

    @Test
    void shouldPropagateProviderRejectionWithoutRetryingOrReturningCheckout() throws Exception {
        responseStatus = 400;
        responseBody = """
                {"error":{"type":"invalid_request_error","message":"Unsupported currency.","param":"currency"}}
                """;
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"),
                Currency.USD);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOfSatisfying(InvalidRequestException.class, providerFailure -> {
                    assertThat(providerFailure.getStatusCode()).isEqualTo(400);
                    assertThat(providerFailure.getParam()).isEqualTo("currency");
                });

        assertThat(awaitStripeRequest().idempotencyKey())
                .isEqualTo("checkout-session:" + stripeCheckoutRequest.paymentAttemptId());
        assertThat(receivedRequests).isEmpty();
    }

    private ReceivedStripeRequest awaitStripeRequest() throws Exception {
        var receivedRequest = receivedRequests.poll(5, TimeUnit.SECONDS);

        assertThat(receivedRequest).as("Stripe SDK must send a request to the local server").isNotNull();

        return receivedRequest;
    }
}
