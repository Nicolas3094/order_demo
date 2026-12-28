package com.orders.messages.orders_demo.app;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Local HTTP server for Stripe SDK tests. Each test configures its own responses. */
public final class StripeHttpStub implements AutoCloseable {

    private final HttpServer server;
    private final Map<Route, StubResponse> responses = new ConcurrentHashMap<>();
    private final Map<QueryRoute, StubResponse> queryResponses = new ConcurrentHashMap<>();
    private final BlockingQueue<StripeRequest> requests = new LinkedBlockingQueue<>();

    public StripeHttpStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handleRequest);
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Clears configured responses and recorded requests between tests. */
    public void reset() {
        responses.clear();
        queryResponses.clear();
        requests.clear();
    }

    /** Configures a JSON response for an exact HTTP method and path. */
    public void respondTo(String method, String path, int status, String jsonBody) {
        responses.put(new Route(method, path), new StubResponse(status, jsonBody, false, () -> { }));
    }

    /** Runs an action after receiving the request, before sending the configured response. */
    public void respondTo(String method, String path, int status, String jsonBody, Runnable beforeResponse) {
        responses.put(new Route(method, path), new StubResponse(status, jsonBody, false, beforeResponse));
    }

    /** Configures a response for an exact method, path and set of query parameters. */
    public void respondTo(String method, String path, Map<String, String> queryParameters, int status, String jsonBody) {
        queryResponses.put(new QueryRoute(method, path, Map.copyOf(queryParameters)),
                new StubResponse(status, jsonBody, false, () -> { }));
    }

    /** Drops matching connections until a response replaces this rule or the server is reset. */
    public void disconnectOn(String method, String path) {
        responses.put(new Route(method, path), new StubResponse(0, "", true, () -> { }));
    }

    public List<StripeRequest> receivedRequests() {
        return List.copyOf(requests);
    }

    /** Returns and removes the requests currently recorded by the server. */
    public List<StripeRequest> drainRequests() {
        var receivedRequests = new ArrayList<StripeRequest>();
        requests.drainTo(receivedRequests);
        return List.copyOf(receivedRequests);
    }

    /** Waits up to five seconds for the next request, removing it from the queue. */
    public StripeRequest awaitRequest() throws InterruptedException {
        var stripeRequest = requests.poll(5, TimeUnit.SECONDS);
        if (stripeRequest == null) {
            throw new AssertionError("Expected a request to the local Stripe HTTP server.");
        }
        return stripeRequest;
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        try (exchange) {
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            requests.add(new StripeRequest(method, path,
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key"), requestBody,
                    decodeForm(requestBody),
                    decodeForm(exchange.getRequestURI().getRawQuery())));
            var defaultResponse = responses.getOrDefault(new Route(method, path),
                    new StubResponse(501, "{\"error\":{\"message\":\"Unconfigured Stripe test request\"}}", false, () -> { }));
            var response = queryResponses.getOrDefault(
                    new QueryRoute(method, path, decodeForm(exchange.getRequestURI().getRawQuery())), defaultResponse);
            if (response.disconnect()) {
                return;
            }
            response.beforeResponse().run();
            byte[] responseBytes = response.jsonBody().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status(), responseBytes.length);
            exchange.getResponseBody().write(responseBytes);
        }
    }

    private static Map<String, String> decodeForm(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        return Arrays.stream(body.split("&"))
                .map(entry -> entry.split("=", 2))
                .collect(Collectors.toMap(entry -> URLDecoder.decode(entry[0], StandardCharsets.UTF_8),
                        entry -> entry.length == 2 ? URLDecoder.decode(entry[1], StandardCharsets.UTF_8) : ""));
    }

    @Override
    public void close() {
        server.stop(0);
    }

    public record StripeRequest(String method, String path, String authorization, String idempotencyKey,
            String body, Map<String, String> form, Map<String, String> queryParameters) {
    }

    private record QueryRoute(String method, String path, Map<String, String> queryParameters) {
    }

    private record Route(String method, String path) {
    }

    private record StubResponse(int status, String jsonBody, boolean disconnect, Runnable beforeResponse) {
    }
}
