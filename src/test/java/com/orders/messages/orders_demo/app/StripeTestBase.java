package com.orders.messages.orders_demo.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.stripe.StripeClient;
import com.sun.net.httpserver.HttpServer;

public abstract class StripeTestBase {
    protected static final String SUCCESS_URL = "http://localhost:3000/checkout/success";
    protected static final String CANCEL_URL = "http://localhost:3000/checkout/cancel";
    protected static final String CHECKOUT_URL = "https://checkout.stripe.test/local";

    protected HttpServer stripeServer;
    protected StripeClient stripeClient;
    protected int responseStatus;
    protected String responseBody;
    protected BlockingQueue<ReceivedStripeRequest> receivedRequests;
    protected StripeCheckoutService stripeCheckoutService;

    protected record ReceivedStripeRequest(
            String method,
            String path,
            String authorization,
            String idempotencyKey,
            Map<String, String> form) {
    }

    @BeforeEach
    void startStub() throws IOException {
        responseStatus = 200;
        responseBody = """
                {"id":"cs_test_local","object":"checkout.session","url":"https://checkout.stripe.test/local"}
                """;
        receivedRequests = new LinkedBlockingQueue<>();
        stripeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stripeServer.createContext("/v1/checkout/sessions", exchange -> {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            receivedRequests
                    .add(new ReceivedStripeRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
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

        stripeClient = StripeClient.builder()
                .setApiKey("sk_test_local_http_stub")
                .setApiBase("http://127.0.0.1:" + stripeServer.getAddress().getPort())
                .setConnectTimeout(2000)
                .setReadTimeout(2000)
                .setMaxNetworkRetries(0)
                .build();

        stripeCheckoutService = new StripeCheckoutService(stripeClient,
                new StripeProperties("sk_test_local_http_stub", "whsec_test_local", SUCCESS_URL, CANCEL_URL), new StripeAmountConverter());
    }

    @AfterEach
    void stopStub() {
        stripeServer.stop(0);
    }

    protected StripeCheckoutService newService() {
        return new StripeCheckoutService(stripeClient,
                new StripeProperties("sk_test_local", "whsec_test_local", "https://success", "https://cancel"),
                new StripeAmountConverter());
    }

    protected static Map<String, String> decodeForm(String requestBody) {
        return Arrays.stream(requestBody.split("&"))
                .map(entry -> entry.split("=", 2))
                .collect(Collectors.toMap(entry -> URLDecoder.decode(entry[0], StandardCharsets.UTF_8),
                        entry -> URLDecoder.decode(entry[1], StandardCharsets.UTF_8)));
    }
}