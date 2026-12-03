package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.orders.messages.orders_demo.app.StripeTestBase;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderOutcome;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderResult;
import com.stripe.exception.ApiException;
import com.sun.net.httpserver.HttpExchange;

/** Verifies real SDK requests and Stripe JSON parsing against a local server, without external credentials. */
class StripePaymentProviderGatewayIntegrationTest extends StripeTestBase {
    private static final String CHECKOUT_ID = "cs_test_lookup";
    private static final String PAYMENT_INTENT_ID = "pi_test_lookup";
    private static final String SESSION_PATH = "/v1/checkout/sessions/" + CHECKOUT_ID;
    private static final String INTENT_PATH = "/v1/payment_intents/" + PAYMENT_INTENT_ID;
    private StripePaymentProviderGateway stripePaymentProviderGateway;
    private PaymentProviderLookup paymentLookup;
    private String paymentIntentResponse;
    private int paymentIntentStatus;
    private final BlockingQueue<GatewayRequest> gatewayRequests = new LinkedBlockingQueue<>();

    @BeforeEach
    void configureLookupServer() {
        paymentIntentStatus = 200;
        paymentIntentResponse = """
                {"id":"pi_test_lookup","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":24600,"currency":"mxn"}
                """;
        stripeServer.removeContext("/v1/checkout/sessions");
        stripeServer.createContext("/v1/checkout/sessions",
                exchange -> respondToStripeRequest(exchange, responseStatus, responseBody));
        stripeServer.createContext("/v1/payment_intents",
                exchange -> respondToStripeRequest(exchange, paymentIntentStatus, paymentIntentResponse));
        stripePaymentProviderGateway = new StripePaymentProviderGateway(stripeClient, new StripeAmountConverter());
        paymentLookup = new PaymentProviderLookup(PaymentProvider.STRIPE, CHECKOUT_ID, null,
                new BigDecimal("246.00"), Currency.MXN);
    }

    @Test
    void shouldReadCompletedSessionAndSucceededIntentThroughSdkAndConfirmMatchingPayment() throws Exception {
        responseBody = checkoutResponse("complete", "paid");

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult).isEqualTo(new PaymentProviderResult(
                PaymentProviderOutcome.SUCCEEDED, PAYMENT_INTENT_ID, null, null));
        var checkoutRequest = awaitStripeRequest();
        assertThat(checkoutRequest.method()).isEqualTo("GET");
        assertThat(checkoutRequest.path()).isEqualTo(SESSION_PATH);
        assertThat(checkoutRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(checkoutRequest.idempotencyKey()).isNull();
        var paymentIntentRequest = awaitStripeRequest();
        assertThat(paymentIntentRequest.method()).isEqualTo("GET");
        assertThat(paymentIntentRequest.path()).isEqualTo(INTENT_PATH);
        assertThat(gatewayRequests).isEmpty();
    }

    @Test
    void shouldConfirmExpiredCheckoutWithoutRequestingPaymentIntent() throws Exception {
        responseBody = checkoutResponse("expired", "unpaid");

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.CANCELLED);
        assertThat(awaitStripeRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(gatewayRequests).isEmpty();
    }

    @Test
    void shouldKeepOpenCheckoutPendingWithoutCreatingOrExpiringAnything() throws Exception {
        responseBody = checkoutResponse("open", "unpaid");

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
        var checkoutRequest = awaitStripeRequest();
        assertThat(checkoutRequest.method()).isEqualTo("GET");
        assertThat(checkoutRequest.path()).isEqualTo(SESSION_PATH);
        assertThat(gatewayRequests).isEmpty();
    }

    @Test
    void shouldKeepCompletedCheckoutUnknownWhenReceivedAmountDoesNotMatch() throws Exception {
        responseBody = checkoutResponse("complete", "paid");
        paymentIntentResponse = """
                {"id":"pi_test_lookup","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":24500,"currency":"mxn"}
                """;

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.UNKNOWN);
        assertThat(awaitStripeRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(awaitStripeRequest().path()).isEqualTo(INTENT_PATH);
        assertThat(gatewayRequests).isEmpty();
    }

    @Test
    void shouldKeepCompletedCheckoutPendingWhenIntentIsStillProcessing() {
        responseBody = checkoutResponse("complete", "unpaid");
        paymentIntentResponse = """
                {"id":"pi_test_lookup","object":"payment_intent","status":"processing",
                 "amount":24600,"amount_received":0,"currency":"mxn"}
                """;

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
    }

    @Test
    void shouldPreserveStripeErrorWhenSessionLookupFailsWithoutRetrying() throws Exception {
        responseStatus = 500;
        responseBody = providerError();

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(awaitStripeRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(gatewayRequests).isEmpty();
    }

    @Test
    void shouldPreserveStripeErrorWhenIntentLookupFailsWithoutConfirmingSuccess() throws Exception {
        responseBody = checkoutResponse("complete", "paid");
        paymentIntentStatus = 500;
        paymentIntentResponse = providerError();

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(awaitStripeRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(awaitStripeRequest().path()).isEqualTo(INTENT_PATH);
        assertThat(gatewayRequests).isEmpty();
    }

    private String checkoutResponse(String checkoutStatus, String paymentStatus) {
        return """
                {"id":"cs_test_lookup","object":"checkout.session","status":"%s",
                 "payment_status":"%s","payment_intent":"pi_test_lookup"}
                """.formatted(checkoutStatus, paymentStatus);
    }

    private String providerError() {
        return """
                {"error":{"type":"api_error","message":"Stripe temporarily unavailable."}}
                """;
    }

    private void respondToStripeRequest(HttpExchange exchange, int statusCode, String body) throws IOException {
        exchange.getRequestBody().readAllBytes();
        gatewayRequests.add(new GatewayRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("Idempotency-Key"), Map.of()));
        byte[] responseBytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(statusCode, responseBytes.length);
        try (var responseStream = exchange.getResponseBody()) {
            responseStream.write(responseBytes);
        }
    }

    private GatewayRequest awaitStripeRequest() throws InterruptedException {
        var stripeRequest = gatewayRequests.poll(5, TimeUnit.SECONDS);
        assertThat(stripeRequest).as("Stripe lookup must reach the local server").isNotNull();
        return stripeRequest;
    }

    private record GatewayRequest(String method, String path, String authorization, String idempotencyKey,
            Map<String, String> form) {
    }
}
