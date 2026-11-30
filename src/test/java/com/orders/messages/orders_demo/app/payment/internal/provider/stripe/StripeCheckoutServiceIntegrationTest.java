package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.stripe.StripeClient;
import com.stripe.exception.InvalidRequestException;
import com.sun.net.httpserver.HttpServer;

/** Exercises the real Stripe SDK against a local HTTP stub, without private keys or external calls. */
class StripeCheckoutServiceIntegrationTest {
    private static final String SUCCESS_URL = "http://localhost:3000/checkout/success";
    private static final String CANCEL_URL = "http://localhost:3000/checkout/cancel";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/local";

    private HttpServer stripeServer;
    private StripeCheckoutService stripeCheckoutService;
    private BlockingQueue<ReceivedStripeRequest> receivedRequests;
    private int responseStatus;
    private String responseBody;

    @BeforeEach
    void setUp() throws Exception {
        responseStatus = 200;
        responseBody = """
                {"id":"cs_test_local","object":"checkout.session","url":"https://checkout.stripe.test/local"}
                """;
        receivedRequests = new LinkedBlockingQueue<>();
        stripeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stripeServer.createContext("/v1/checkout/sessions", exchange -> {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedRequests.add(new ReceivedStripeRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"), decodeForm(requestBody)));
            byte[] responseBytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus, responseBytes.length);
            try (var responseStream = exchange.getResponseBody()) {
                responseStream.write(responseBytes);
            }
        });
        stripeServer.start();
        var stripeClient = StripeClient.builder().setApiKey("sk_test_local_http_stub")
                .setApiBase("http://127.0.0.1:" + stripeServer.getAddress().getPort())
                .setConnectTimeout(2000).setReadTimeout(2000).setMaxNetworkRetries(0).build();
        stripeCheckoutService = new StripeCheckoutService(stripeClient,
                new StripeProperties("sk_test_local_http_stub", SUCCESS_URL, CANCEL_URL), new StripeAmountConverter());
    }

    @AfterEach
    void tearDown() {
        stripeServer.stop(0);
    }

    @Test
    void shouldSendConvertedTotalAndCorrelationThroughRealSdkAndReturnHostedSession() throws Exception {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("247.35"), Currency.EUR);

        var stripeCheckoutResponse = stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest);

        var receivedRequest = awaitStripeRequest();
        assertThat(receivedRequest.method()).isEqualTo("POST");
        assertThat(receivedRequest.path()).isEqualTo("/v1/checkout/sessions");
        assertThat(receivedRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(receivedRequest.idempotencyKey()).isEqualTo("checkout-session:" + stripeCheckoutRequest.paymentAttemptId());
        assertThat(receivedRequest.form())
                .containsEntry("mode", "payment")
                .containsEntry("success_url", SUCCESS_URL)
                .containsEntry("cancel_url", CANCEL_URL)
                .containsEntry("client_reference_id", stripeCheckoutRequest.paymentAttemptId().toString())
                .containsEntry("metadata[paymentAttemptId]", stripeCheckoutRequest.paymentAttemptId().toString())
                .containsEntry("payment_intent_data[metadata][paymentAttemptId]", stripeCheckoutRequest.paymentAttemptId().toString())
                .containsEntry("line_items[0][quantity]", "1")
                .containsEntry("line_items[0][price_data][currency]", "eur")
                .containsEntry("line_items[0][price_data][unit_amount]", "24735");
        assertThat(stripeCheckoutResponse.sessionId()).isEqualTo("cs_test_local");
        assertThat(stripeCheckoutResponse.checkoutUrl()).isEqualTo(CHECKOUT_URL);
    }

    @Test
    void shouldReuseSameExternalKeyAndParametersWhenSameAttemptIsSubmittedAgain() throws Exception {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"), Currency.MXN);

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
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"), Currency.USD);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOfSatisfying(InvalidRequestException.class, providerFailure -> {
                    assertThat(providerFailure.getStatusCode()).isEqualTo(400);
                    assertThat(providerFailure.getParam()).isEqualTo("currency");
                });

        assertThat(awaitStripeRequest().idempotencyKey()).isEqualTo("checkout-session:" + stripeCheckoutRequest.paymentAttemptId());
        assertThat(receivedRequests).isEmpty();
    }

    private ReceivedStripeRequest awaitStripeRequest() throws Exception {
        var receivedRequest = receivedRequests.poll(5, TimeUnit.SECONDS);
        assertThat(receivedRequest).as("Stripe SDK must send a request to the local server").isNotNull();
        return receivedRequest;
    }

    private Map<String, String> decodeForm(String requestBody) {
        return Arrays.stream(requestBody.split("&"))
                .map(entry -> entry.split("=", 2))
                .collect(Collectors.toMap(entry -> URLDecoder.decode(entry[0], StandardCharsets.UTF_8),
                        entry -> URLDecoder.decode(entry[1], StandardCharsets.UTF_8)));
    }

    private record ReceivedStripeRequest(String method, String path, String authorization,
            String idempotencyKey, Map<String, String> form) {
    }
}
