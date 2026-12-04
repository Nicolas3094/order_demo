package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.orders.messages.orders_demo.app.payment.internal.reconciliation.PaymentReconciliationJob;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.EntityManager;

@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000"
})
@SpringBootTest(properties = {
        "payments.stripe.success-url=http://localhost:3000/checkout/success",
        "payments.stripe.cancel-url=http://localhost:3000/checkout/cancel"
})
class PaymentCheckoutRecoveryIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String CHECKOUT_ID = "cs_test_recovery";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/recovery";
    @Autowired
    private PaymentCheckoutService paymentCheckoutService;
    @Autowired
    private PaymentCheckoutRecoveryService checkoutRecoveryService;
    @Autowired
    private PaymentCheckoutRequestRepository checkoutRequestRepository;
    @Autowired
    private PaymentAttemptCreationService paymentCreationService;
    @Autowired
    private PaymentAttemptTransitionService paymentTransitionService;
    @Autowired
    private PaymentReconciliationJob paymentReconciliationJob;
    @Autowired
    private PaymentAttemptRepository paymentRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private StripeHttpStub stripeStub;
    @MockitoSpyBean
    private PaymentCheckoutStateService checkoutStateService;
    @MockitoSpyBean
    private StripeProperties stripeProperties;

    private UUID customerId;
    private UUID productId;
    private UUID orderId;
    private UUID paymentId;
    private CreatePaymentAttemptRequest createPaymentRequest;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        stripeStub.respondTo("POST", "/v1/checkout/sessions", 200, checkoutSessionJson("open", "unpaid"));
        createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Recovery customer"));
            customerId = customer.getId();
            var product = productRepository.saveAndFlush(ProductEntity.builder()
                    .sku("RECOVERY-" + UUID.randomUUID())
                    .name("Recovery product")
                    .description("Product")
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
                            .description("Item")
                            .unitPrice(new BigDecimal("123.00"))
                            .quantity(2L)
                            .build())
                    .build());
            orderId = order.getId();
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRepository.deleteAll(paymentRepository.findByOrderId(orderId));
            paymentRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            productRepository.deleteById(productId);
            customerRepository.deleteById(customerId);
        });
    }

    @Test
    void shouldReplaySameSavedRequestAndIdempotencyKeyWithoutReservingStockAgain() throws Exception {
        createCheckoutWithFailedAssociation();
        var originalRequest = stripeStub.awaitRequest();
        var processingState = readCheckoutState();

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId).orElseThrow();

        var replayedRequest = stripeStub.awaitRequest();
        assertThat(replayedRequest).isEqualTo(originalRequest);
        assertThat(replayedRequest.idempotencyKey()).isEqualTo("checkout-session:" + paymentId);
        assertThat(recoveredCheckout.providerCheckoutId()).isEqualTo(CHECKOUT_ID);
        assertThat(recoveredCheckout.checkoutUrl()).isEqualTo(CHECKOUT_URL);
        assertThat(readCheckoutState().stock()).isEqualTo(processingState.stock()).isEqualTo(8L);
        assertThat(readCheckoutState().paymentStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(checkoutRequestRepository.findById(paymentId)).isPresent();
    }

    @Test
    void shouldReplayOriginalUrlsEvenWhenCurrentConfigurationChanges() throws Exception {
        createCheckoutWithFailedAssociation();
        var originalRequest = stripeStub.awaitRequest();
        doReturn("https://changed.example/success").when(stripeProperties).successUrl();
        doReturn("https://changed.example/cancel").when(stripeProperties).cancelUrl();

        checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(stripeStub.awaitRequest()).isEqualTo(originalRequest);
        assertThat(readCheckoutState().checkoutId()).isEqualTo(CHECKOUT_ID);
    }

    @Test
    void shouldReturnSavedAssociationWithoutAnotherStripeCallOrVersionChange() throws Exception {
        var createdCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);
        paymentId = createdCheckout.paymentAttemptId();
        stripeStub.awaitRequest();
        var initialCheckoutState = readCheckoutState();

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).contains(createdCheckout);
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(longs = { 23, 24, 48 })
    void shouldRefuseOldRequestsWithoutCallingStripeOrReleasingStock(long hoursSincePreparation) throws Exception {
        createCheckoutWithFailedAssociation();
        stripeStub.awaitRequest();
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_checkout_request SET prepared_at = :preparedAt WHERE payment_id = :paymentId")
                .setParameter("preparedAt", Instant.now().minusSeconds(hoursSincePreparation * 3600))
                .setParameter("paymentId", paymentId).executeUpdate());
        var initialCheckoutState = readCheckoutState();

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).isEmpty();
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRefuseLegacyAttemptWithoutSavedRequestWithoutCallingStripe() {
        paymentId = paymentCreationService.createPaymentAttempt(orderId, createPaymentRequest).id();
        paymentTransitionService.startProcessing(orderId, paymentId);
        var initialCheckoutState = readCheckoutState();

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).isEmpty();
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRefuseRequestFromAnotherFormatWithoutCallingStripe() throws Exception {
        createCheckoutWithFailedAssociation();
        stripeStub.awaitRequest();
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_checkout_request SET request_version = 0 WHERE payment_id = :paymentId")
                .setParameter("paymentId", paymentId).executeUpdate());
        var initialCheckoutState = readCheckoutState();

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).isEmpty();
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRecoverMissingCheckoutInJobThenConfirmSuccessfulPayment() throws Exception {
        createCheckoutWithFailedAssociation();
        var originalRequest = stripeStub.awaitRequest();
        stripeStub.respondTo("GET", "/v1/checkout/sessions/" + CHECKOUT_ID, 200,
                checkoutSessionJson("complete", "paid"));
        stripeStub.respondTo("GET", "/v1/payment_intents/pi_test_recovery", 200, """
                {"id":"pi_test_recovery","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":24600,"currency":"mxn"}
                """);
        markPaymentDueForReconciliation();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(stripeStub.awaitRequest()).isEqualTo(originalRequest);
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        assertThat(stripeStub.awaitRequest().path()).isEqualTo("/v1/payment_intents/pi_test_recovery");
        assertThat(readCheckoutState().paymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(readCheckoutState().orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(readCheckoutState().stock()).isEqualTo(8L);
        assertThat(readCheckoutState().checkoutId()).isEqualTo(CHECKOUT_ID);
    }

    @Test
    void shouldKeepReservationWhenJobCannotRecoverOldRequest() throws Exception {
        createCheckoutWithFailedAssociation();
        stripeStub.awaitRequest();
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_checkout_request SET prepared_at = :preparedAt WHERE payment_id = :paymentId")
                .setParameter("preparedAt", Instant.now().minusSeconds(24 * 3600))
                .setParameter("paymentId", paymentId).executeUpdate());
        markPaymentDueForReconciliation();
        var initialCheckoutState = readCheckoutState();

        paymentReconciliationJob.reconcileProcessingPayments();

        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldBlockUserCheckoutRetryAfterRecoveryWindowInsteadOfCreatingAnotherSession() throws Exception {
        createCheckoutWithFailedAssociation();
        stripeStub.awaitRequest();
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_checkout_request SET prepared_at = :preparedAt WHERE payment_id = :paymentId")
                .setParameter("preparedAt", Instant.now().minusSeconds(24 * 3600))
                .setParameter("paymentId", paymentId).executeUpdate());
        var initialCheckoutState = readCheckoutState();

        Throwable retryFailure = catchThrowable(
                () -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest));

        assertThat(retryFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Checkout recovery requires manual provider confirmation.");
        assertThat(readCheckoutState()).isEqualTo(initialCheckoutState);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRemoveStoredRequestWhenItsPaymentIsDeleted() throws Exception {
        var createdCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);
        paymentId = createdCheckout.paymentAttemptId();
        stripeStub.awaitRequest();

        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRepository.deleteById(paymentId);
            paymentRepository.flush();
        });

        assertThat(checkoutRequestRepository.findById(paymentId)).isEmpty();
    }

    private void createCheckoutWithFailedAssociation() throws Exception {
        var associationFailure = new DataAccessResourceFailureException("Association could not be stored.");
        doThrow(associationFailure)
                .doCallRealMethod()
                .when(checkoutStateService)
                .associateCheckout(any(), any(), any(), any(), any());

        Throwable creationFailure = catchThrowable(
                () -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest));

        assertThat(creationFailure).isSameAs(associationFailure);
        var persistedPayment = paymentRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey())
                .orElseThrow();
        paymentId = persistedPayment.getId();
        assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(persistedPayment.getProviderCheckoutId()).isNull();
    }

    private void markPaymentDueForReconciliation() {
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_attempt SET updated_at = :updatedAt WHERE id = :paymentId")
                .setParameter("updatedAt", Instant.now().minusSeconds(1200))
                .setParameter("paymentId", paymentId).executeUpdate());
    }

    private CheckoutState readCheckoutState() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            var payment = paymentRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            return new CheckoutState(payment.getStatus(), payment.getVersion(), payment.getProviderCheckoutId(),
                    order.getStatus(), order.getVersion(),
                    productRepository.findById(productId).orElseThrow().getQuantity());
        });
    }

    private record CheckoutState(PaymentStatus paymentStatus, Long paymentVersion, String checkoutId,
            OrderStatus orderStatus, Long orderVersion, Long stock) {
    }

    private static String checkoutSessionJson(String status, String paymentStatus) {
        return """
                {"id":"%s","object":"checkout.session","url":"%s",
                 "status":"%s","payment_status":"%s","payment_intent":"pi_test_recovery"}
                """.formatted(CHECKOUT_ID, CHECKOUT_URL, status, paymentStatus);
    }
}
