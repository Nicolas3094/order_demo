package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutStateService;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;
import com.orders.messages.orders_demo.app.payment.internal.cancellation.PaymentCancellationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import com.stripe.exception.ApiException;
import com.stripe.exception.InvalidRequestException;

import jakarta.persistence.EntityManager;

/** Exercises cancellation with real database transactions and the Stripe SDK against a local HTTP server. */
@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000",
        "payments.refund-reconciliation.initial-delay=3600000"
})
@SpringBootTest
class StripePaymentCancellationIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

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

    @Autowired
    private PaymentCancellationService paymentCancellationService;
    @Autowired
    private StripeHttpStub stripeStub;
    private UUID customerId;
    private UUID productId;
    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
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
        configureCheckoutLookup("open", "unpaid");
        configureCheckoutExpiration("expired", "unpaid");

        var cancelledPaymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(cancelledPaymentResponse.id()).isEqualTo(paymentId);
        assertThat(cancelledPaymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
        assertStripeRequest("GET", SESSION_PATH);
        assertStripeRequest("POST", SESSION_PATH + "/expire");
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertCancelledCheckout();
    }

    @Test
    void shouldCancelLocallyWhenRemoteCheckoutIsAlreadyExpiredWithoutExpiringAgain() throws Exception {
        configureCheckoutLookup("expired", "unpaid");

        paymentCancellationService.cancelPayment(orderId, paymentId);

        assertStripeRequest("GET", SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertCancelledCheckout();
    }

    @Test
    void shouldReturnRepeatedCancellationWithoutContactingStripeOrRestoringStockTwice() throws Exception {
        configureCheckoutLookup("open", "unpaid");
        configureCheckoutExpiration("expired", "unpaid");
        paymentCancellationService.cancelPayment(orderId, paymentId);
        stripeStub.awaitRequest();
        stripeStub.awaitRequest();
        var cancelledCheckoutState = readCheckoutState();

        var repeatedPaymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(repeatedPaymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(readCheckoutState()).isEqualTo(cancelledCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "complete,paid", "complete,unpaid", "open,paid" })
    void shouldRejectNonCancelableRemoteCheckoutWithoutChangingPaymentOrderOrStock(
            String checkoutStatus, String paymentStatus) throws Exception {
        configureCheckoutLookup(checkoutStatus, paymentStatus);
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeRequest("GET", SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenRemoteLookupFails() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 500, PROVIDER_ERROR);
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeRequest("GET", SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenRemoteExpirationFails() throws Exception {
        configureCheckoutLookup("open", "unpaid");
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 500, PROVIDER_ERROR);
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeRequest("GET", SESSION_PATH);
        assertStripeRequest("POST", SESSION_PATH + "/expire");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenStripeRejectsExpirationAfterInitialOpenLookup() throws Exception {
        configureCheckoutLookup("open", "unpaid");
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 400, """
                {"error":{"type":"invalid_request_error","message":"Session is no longer open."}}
                """);
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeRequest("GET", SESSION_PATH);
        assertStripeRequest("POST", SESSION_PATH + "/expire");
    }

    @Test
    void shouldNotCancelLocallyWhenExpirationResponseIsNotExpired() {
        configureCheckoutLookup("open", "unpaid");
        configureCheckoutExpiration("open", "unpaid");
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
        configureCheckoutLookup("open", "unpaid");
        configureCheckoutExpiration("expired", "unpaid");
        var stateBeforeLocalFailure = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidOrderStateException.class);
        assertThat(readCheckoutState()).isEqualTo(stateBeforeLocalFailure);
        assertStripeRequest("GET", SESSION_PATH);
        assertStripeRequest("POST", SESSION_PATH + "/expire");

        transactionTemplate.executeWithoutResult(
                transactionStatus -> orderRepository.findById(orderId).orElseThrow().paymentInProgress());
        configureCheckoutLookup("expired", "unpaid");

        paymentCancellationService.cancelPayment(orderId, paymentId);

        assertStripeRequest("GET", SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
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
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectPaymentFromAnotherOrderBeforeContactingStripe() {
        var initialCheckoutState = readCheckoutState();
        UUID anotherOrderId = UUID.randomUUID();

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(anotherOrderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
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
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "open", "expired" })
    void shouldRejectAnotherSessionFromLookupWithoutChangingPaymentOrderOrStock(String sessionStatus) throws Exception {
        var providerResponse = new ObjectMapper().createObjectNode();
        providerResponse.put("id", "cs_another_session");
        providerResponse.put("object", "checkout.session");
        providerResponse.put("status", sessionStatus);
        providerResponse.put("payment_status", "unpaid");
        stripeStub.respondTo("GET", SESSION_PATH, 200, providerResponse.toString());
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(() -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider checkout ID does not match the requested session.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeRequest("GET", SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "cs_another_session" })
    void shouldRejectMissingOrDifferentExpirationReferenceWithoutChangingLocalState(String returnedCheckoutId) throws Exception {
        configureCheckoutLookup("open", "unpaid");
        var providerResponse = new ObjectMapper().createObjectNode();
        providerResponse.put("id", returnedCheckoutId);
        providerResponse.put("object", "checkout.session");
        providerResponse.put("status", "expired");
        providerResponse.put("payment_status", "unpaid");
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 200, providerResponse.toString());
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(() -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider checkout ID does not match the requested session.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertStripeRequest("GET", SESSION_PATH);
        assertStripeRequest("POST", SESSION_PATH + "/expire");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectMissingPaymentBeforeContactingStripeOrChangingReservation() {
        UUID missingPaymentId = UUID.randomUUID();
        var initialCheckoutState = readCheckoutState();

        Throwable cancellationFailure = catchThrowable(() -> paymentCancellationService.cancelPayment(orderId, missingPaymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    private void configureCheckoutLookup(String checkoutStatus, String paymentStatus) {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutSessionJson(checkoutStatus, paymentStatus));
    }

    private void configureCheckoutExpiration(String checkoutStatus, String paymentStatus) {
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 200, checkoutSessionJson(checkoutStatus, paymentStatus));
    }

    private String checkoutSessionJson(String checkoutStatus, String paymentStatus) {
        return """
                {"id":"%s","object":"checkout.session","status":"%s","payment_status":"%s"}
                """.formatted(CHECKOUT_ID, checkoutStatus, paymentStatus);
    }

    private void assertStripeRequest(String expectedMethod, String expectedPath) throws InterruptedException {
        var stripeRequest = stripeStub.awaitRequest();

        assertThat(stripeRequest.method()).isEqualTo(expectedMethod);
        assertThat(stripeRequest.path()).isEqualTo(expectedPath);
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

    private record CheckoutState(PaymentStatus paymentStatus, Long paymentVersion, String providerRef,
            OrderStatus orderStatus, Long orderVersion, BigDecimal total, Long stock) {
    }
}
