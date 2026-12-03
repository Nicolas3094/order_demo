package com.orders.messages.orders_demo.app.payment.internal.cancellation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderItemEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutStateService;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;
import com.stripe.StripeClient;
import com.stripe.exception.ApiException;
import com.stripe.exception.InvalidRequestException;
import com.sun.net.httpserver.HttpServer;

/** Exercises cancellation with real database transactions and the Stripe SDK against a local HTTP server. */
class PaymentCancellationServiceIntegrationTest extends PostgresContainer {
    private static final String CHECKOUT_ID = "cs_test_cancellation";
    private static final String SESSION_PATH = "/v1/checkout/sessions/" + CHECKOUT_ID;
    private static final String PROVIDER_ERROR = """
            {"error":{"type":"api_error","message":"Stripe temporarily unavailable."}}
            """;

    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private PaymentAttemptCreationService paymentAttemptCreationService;
    @Autowired
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Autowired
    private PaymentCheckoutStateService paymentCheckoutStateService;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private PaymentCancellationService paymentCancellationService;
    private HttpServer stripeServer;
    private final BlockingQueue<StripeResponse> stripeResponses = new LinkedBlockingQueue<>();
    private final BlockingQueue<StripeRequest> stripeRequests = new LinkedBlockingQueue<>();
    private UUID customerId;
    private UUID productId;
    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    void setUp() throws IOException {
        startStripeServer();
        var stripeClient = StripeClient.builder()
                .setApiKey("sk_test_cancellation")
                .setApiBase("http://127.0.0.1:" + stripeServer.getAddress().getPort())
                .setConnectTimeout(2000)
                .setReadTimeout(2000)
                .setMaxNetworkRetries(0)
                .build();
        paymentCancellationService = new PaymentCancellationService(
                stripeClient, paymentAttemptRepository, paymentAttemptTransitionService);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Cancellation customer"));
            customerId = customer.getId();
            var product = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku("CANCEL-" + UUID.randomUUID())
                    .name("Cancellation product")
                    .description("Product for cancellation integration")
                    .price(new BigDecimal("123.00"))
                    .currency(Currency.MXN)
                    .quantity(10L)
                    .build());
            productId = product.getId();
            var order = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku(product.getSku())
                            .description("Cancellation item")
                            .unitPrice(new BigDecimal("123.00"))
                            .quantity(2L)
                            .build())
                    .build());
            orderId = order.getId();
        });
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE,
                UUID.randomUUID().toString());
        var paymentAttemptResponse = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest);
        paymentId = paymentAttemptResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        paymentCheckoutStateService.associateCheckout(orderId, paymentId, PaymentProvider.STRIPE,
                CHECKOUT_ID, "https://checkout.stripe.test/cancellation");
    }

    @AfterEach
    void cleanUp() {
        stripeServer.stop(0);
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentAttemptRepository.deleteAll(paymentAttemptRepository.findByOrderId(orderId));
            paymentAttemptRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            productRepository.deleteById(productId);
            customerRepository.deleteById(customerId);
        });
    }

    @Test
    void shouldExpireRemoteCheckoutThenCancelPaymentRestoreStockAndReturnOrderToPending() throws Exception {
        enqueueCheckout("open", "unpaid");
        enqueueCheckout("expired", "unpaid");

        var cancelledPaymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(cancelledPaymentResponse.id()).isEqualTo(paymentId);
        assertThat(cancelledPaymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("POST", SESSION_PATH + "/expire"));
        assertThat(stripeRequests).isEmpty();
        assertCancelledCheckout();
    }

    @Test
    void shouldCancelLocallyWhenRemoteCheckoutIsAlreadyExpiredWithoutExpiringAgain() throws Exception {
        enqueueCheckout("expired", "unpaid");

        paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(stripeRequests).isEmpty();
        assertCancelledCheckout();
    }

    @Test
    void shouldReturnRepeatedCancellationWithoutContactingStripeOrRestoringStockTwice() throws Exception {
        enqueueCheckout("open", "unpaid");
        enqueueCheckout("expired", "unpaid");
        paymentCancellationService.cancelPayment(orderId, paymentId);
        awaitStripeRequest();
        awaitStripeRequest();
        var cancelledCheckoutState = readCheckoutState();

        var repeatedPaymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(repeatedPaymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(readCheckoutState()).isEqualTo(cancelledCheckoutState);
        assertThat(stripeRequests).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "complete,paid", "complete,unpaid", "open,paid" })
    void shouldRejectNonCancelableRemoteCheckoutWithoutChangingPaymentOrderOrStock(
            String checkoutStatus, String paymentStatus) throws Exception {
        enqueueCheckout(checkoutStatus, paymentStatus);
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(stripeRequests).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenRemoteLookupFails() throws Exception {
        stripeResponses.add(new StripeResponse(500, PROVIDER_ERROR));
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(stripeRequests).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenRemoteExpirationFails() throws Exception {
        enqueueCheckout("open", "unpaid");
        stripeResponses.add(new StripeResponse(500, PROVIDER_ERROR));
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("POST", SESSION_PATH + "/expire"));
        assertThat(stripeRequests).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenStripeRejectsExpirationAfterInitialOpenLookup() throws Exception {
        enqueueCheckout("open", "unpaid");
        stripeResponses.add(new StripeResponse(400, """
                {"error":{"type":"invalid_request_error","message":"Session is no longer open."}}
                """));
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("POST", SESSION_PATH + "/expire"));
    }

    @Test
    void shouldNotCancelLocallyWhenExpirationResponseIsNotExpired() {
        enqueueCheckout("open", "unpaid");
        enqueueCheckout("open", "unpaid");
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Stripe checkout expiration could not be confirmed.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
    }

    @Test
    void shouldRollBackLocalCancellationAfterRemoteExpirationAndCompleteItOnRetry() throws Exception {
        transactionTemplate.executeWithoutResult(
                transactionStatus -> orderRepository.findById(orderId).orElseThrow().markAsPending());
        enqueueCheckout("open", "unpaid");
        enqueueCheckout("expired", "unpaid");
        var stateBeforeLocalFailure = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidOrderStateException.class);
        assertThat(readCheckoutState()).isEqualTo(stateBeforeLocalFailure);
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("POST", SESSION_PATH + "/expire"));

        transactionTemplate.executeWithoutResult(
                transactionStatus -> orderRepository.findById(orderId).orElseThrow().paymentInProgress());
        enqueueCheckout("expired", "unpaid");

        paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(awaitStripeRequest()).isEqualTo(new StripeRequest("GET", SESSION_PATH));
        assertThat(stripeRequests).isEmpty();
        assertCancelledCheckout();
    }

    @Test
    void shouldRejectCallerTransactionBeforeContactingStripeOrChangingCheckout() {
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(() -> transactionTemplate.executeWithoutResult(
                transactionStatus -> paymentCancellationService.cancelPayment(orderId, paymentId)));

        assertThat(cancellationFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Payment cancellation must run outside a database transaction.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeRequests).isEmpty();
    }

    @Test
    void shouldRejectPaymentFromAnotherOrderBeforeContactingStripe() {
        var initialCheckoutState = readCheckoutState();
        UUID anotherOrderId = UUID.randomUUID();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(anotherOrderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeRequests).isEmpty();
    }

    @Test
    void shouldRejectSucceededPaymentWithoutContactingStripeOrRestoringStock() {
        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "pi_already_paid");
        var paidCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        assertThat(readCheckoutState()).isEqualTo(paidCheckoutState);
        assertThat(stripeRequests).isEmpty();
    }

    private void startStripeServer() throws IOException {
        stripeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stripeServer.createContext("/v1/checkout/sessions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            stripeRequests.add(new StripeRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath()));
            StripeResponse stripeResponse;
            try {
                stripeResponse = stripeResponses.poll(5, TimeUnit.SECONDS);
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
                throw new IOException("Stripe test server interrupted.", interruption);
            }
            assertThat(stripeResponse).as("Every Stripe request must have a configured response").isNotNull();
            byte[] responseBytes = stripeResponse.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(stripeResponse.statusCode(), responseBytes.length);
            try (var responseStream = exchange.getResponseBody()) {
                responseStream.write(responseBytes);
            }
        });
        stripeServer.start();
    }

    private void enqueueCheckout(String checkoutStatus, String paymentStatus) {
        stripeResponses.add(new StripeResponse(200, """
                {"id":"%s","object":"checkout.session","status":"%s","payment_status":"%s"}
                """.formatted(CHECKOUT_ID, checkoutStatus, paymentStatus)));
    }

    private StripeRequest awaitStripeRequest() throws InterruptedException {
        var stripeRequest = stripeRequests.poll(5, TimeUnit.SECONDS);
        assertThat(stripeRequest).as("Stripe request must reach the local server").isNotNull();
        return stripeRequest;
    }

    private void assertCancelledCheckout() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(payment.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
            assertThat(payment.getProviderRef()).isNull();
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
            assertThat(order.getItems()).hasSize(1);
            assertThat(order.getItems().getFirst().getQuantity()).isEqualTo(2L);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(10L);
            assertThat(paymentAttemptRepository.findByOrderId(orderId)).hasSize(1);
        });
    }

    private CheckoutState readCheckoutState() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            var payment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            return new CheckoutState(payment.getStatus(), payment.getVersion(), payment.getProviderRef(),
                    order.getStatus(), order.getVersion(), order.getAmountTotal(),
                    productRepository.findById(productId).orElseThrow().getQuantity());
        });
    }

    private record StripeResponse(int statusCode, String body) {
    }

    private record StripeRequest(String method, String path) {
    }

    private record CheckoutState(PaymentStatus paymentStatus, Long paymentVersion, String providerRef,
            OrderStatus orderStatus, Long orderVersion, BigDecimal total, Long stock) {
    }
}
