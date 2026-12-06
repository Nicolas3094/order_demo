package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeRefundStatus;
import com.stripe.exception.InvalidRequestException;

import jakarta.persistence.EntityManager;

@SpringBootTest
@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000"
})
class PaymentRefundServiceIntegrationTest extends PostgresContainer {

    private static final String PROVIDER_PAYMENT_REF = "pi_refund_original";
    private static final String PROVIDER_REFUND_ID = "re_refund_confirmed";
    private static final String FAILURE_REASON = "declined";

    @Autowired
    private PaymentRefundService paymentRefundService;
    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private StripeHttpStub stripeStub;

    private UUID customerId;
    private UUID orderId;
    private UUID paymentId;
    private String paymentIdempotencyKey;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        paymentIdempotencyKey = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(transactionStatus -> {

            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Refund customer"));

            customerId = customer.getId();

            var order = OrderEntity.builder().customerId(customerId).currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku("REFUND-SKU")
                            .description("Refund item")
                            .quantity(2L)
                            .unitPrice(new BigDecimal("123.00"))
                            .build())
                    .build();

            order.paymentInProgress();
            order.markAsPaid();
            orderId = orderRepository.saveAndFlush(order).getId();

            paymentId = paymentAttemptRepository.saveAndFlush(
                    PaymentAttemptEntity.builder()
                            .orderId(orderId)
                            .provider(PaymentProvider.STRIPE)
                            .providerRef(PROVIDER_PAYMENT_REF)
                            .idempotencyKey(paymentIdempotencyKey)
                            .amount(new BigDecimal("246.00"))
                            .currency(Currency.MXN)
                            .status(PaymentStatus.SUCCEEDED)
                            .build())
                    .getId();
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey)
                    .ifPresent(paymentRefundRepository::delete);
            paymentRefundRepository.flush();
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            customerRepository.deleteById(customerId);
        });
    }

    @ParameterizedTest
    @CsvSource({
            "PENDING,PENDING",
            "SUCCEEDED,SUCCEEDED",
            "FAILED,FAILED",
            "REQUIRES_ACTION,REQUIRES_ACTION",
            "CANCELED,CANCELLED" })
    void shouldPersistStripeRefundResultWithoutChangingOriginalPaymentOrPaidOrder(
            StripeRefundStatus stripeStatus, RefundStatus refundStatus) throws Exception {
        respondWithStripeRefund(stripeStatus);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        var stripeRequest = stripeStub.awaitRequest();
        var persistedRefund = readRefund();
        assertThat(paymentRefundResponse.id()).isEqualTo(persistedRefund.getId());
        assertThat(paymentRefundResponse.paymentAttemptId()).isEqualTo(paymentId);
        assertThat(paymentRefundResponse.amount()).isEqualByComparingTo("246.00");
        assertThat(paymentRefundResponse.currency()).isEqualTo(Currency.MXN);
        assertThat(paymentRefundResponse.status()).isEqualTo(refundStatus);
        assertThat(persistedRefund.getStatus()).isEqualTo(refundStatus);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getProviderPaymentRef()).isEqualTo(PROVIDER_PAYMENT_REF);
        assertThat(persistedRefund.getCreatedAt()).isNotNull();
        assertThat(persistedRefund.getUpdatedAt()).isNotNull();
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.path()).isEqualTo("/v1/refunds");
        assertThat(stripeRequest.form()).containsEntry("payment_intent", PROVIDER_PAYMENT_REF)
                .doesNotContainKey("amount");
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + persistedRefund.getId());
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @Test
    void shouldPersistFailureReasonReturnedByStripe() {
        respondWithStripeRefund(StripeRefundStatus.FAILED);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.failureReason()).isEqualTo(FAILURE_REASON);
        assertThat(readRefund().getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @ParameterizedTest
    @EnumSource(value = StripeRefundStatus.class, mode = EnumSource.Mode.EXCLUDE, names = { "UNKNOWN" })
    void shouldReuseStoredRefundWithoutAnotherProviderRequest(StripeRefundStatus stripeStatus) {
        respondWithStripeRefund(stripeStatus);
        var firstRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);
        stripeStub.drainRequests();

        var repeatedRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(repeatedRefundResponse.id()).isEqualTo(firstRefundResponse.id());
        assertThat(repeatedRefundResponse.status()).isEqualTo(firstRefundResponse.status());
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertThat(findRefundsForPayment()).hasSize(1);
        assertOriginalPaymentAndOrderUnchanged();
    }

    @Test
    void shouldKeepCreatedRefundWhenStripeFailsAndReuseSameIdOnRetry() throws Exception {
        stripeStub.respondTo("POST", "/v1/refunds", 400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Refund request rejected.\"}}");

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        var firstStripeRequest = stripeStub.awaitRequest();
        var createdRefund = readRefund();
        assertThat(refundFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(createdRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(createdRefund.getProviderRefundId()).isNull();
        assertThat(createdRefund.getFailureReason()).isNull();
        assertOriginalPaymentAndOrderUnchanged();

        respondWithStripeRefund(StripeRefundStatus.SUCCEEDED);

        var retriedRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        var retriedStripeRequest = stripeStub.awaitRequest();
        assertThat(retriedRefundResponse.id()).isEqualTo(createdRefund.getId());
        assertThat(retriedRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(retriedStripeRequest.idempotencyKey()).isEqualTo(firstStripeRequest.idempotencyKey());
        assertThat(findRefundsForPayment()).hasSize(1);
    }

    @Test
    void shouldReusePreviouslyCommittedCreatedRefund() {
        UUID existingRefundId = transactionTemplate.execute(transactionStatus -> {
            var paymentAttempt = paymentAttemptRepository.findById(paymentId).orElseThrow();
            return paymentRefundRepository.saveAndFlush(PaymentRefundEntity.builder()
                    .paymentAttempt(paymentAttempt).idempotencyKey(paymentIdempotencyKey).build()).getId();
        });
        respondWithStripeRefund(StripeRefundStatus.SUCCEEDED);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(existingRefundId);
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(findRefundsForPayment()).hasSize(1);
    }

    @Test
    void shouldKeepCreatedRefundWhenStripeReturnsUnknownStatus() {
        respondWithStripeRefund(StripeRefundStatus.UNKNOWN);

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(IllegalStateException.class).hasMessage("Unknown Stripe refund status.");
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(readRefund().getProviderRefundId()).isNull();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @Test
    void shouldRollBackProviderResultWhenFailureDetailsAreInvalid() {
        stripeStub.respondTo("POST", "/v1/refunds", 200,
                "{\"id\":\"re_refund_confirmed\",\"object\":\"refund\",\"status\":\"failed\"}");

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(NullPointerException.class)
                .hasMessage("Refund failure reason is required.");
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(readRefund().getProviderRefundId()).isNull();
        assertThat(readRefund().getFailureReason()).isNull();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @Test
    void shouldRejectMissingPaymentWithoutCreatingRefundOrCallingStripe() {
        UUID missingPaymentId = UUID.randomUUID();

        Throwable refundFailure = catchThrowable(
                () -> paymentRefundService.initializeRefund(orderId, missingPaymentId));

        assertThat(refundFailure).isInstanceOf(PaymentNotFoundException.class);
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectPaymentFromAnotherOrderWithoutCreatingRefundOrCallingStripe() {
        UUID anotherOrderId = UUID.randomUUID();

        Throwable refundFailure = catchThrowable(
                () -> paymentRefundService.initializeRefund(anotherOrderId, paymentId));

        assertThat(refundFailure).isInstanceOf(PaymentNotFoundException.class);
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "SUCCEEDED")
    void shouldRejectPaymentThatDidNotSucceedWithoutCreatingRefund(PaymentStatus paymentStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            paymentId = paymentAttemptRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId).provider(PaymentProvider.STRIPE).status(paymentStatus)
                    .idempotencyKey(paymentIdempotencyKey).amount(new BigDecimal("246.00"))
                    .currency(Currency.MXN).build()).getId();
        });

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only succeeded payments can be refunded.");
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(paymentStatus);
    }

    @Test
    void shouldRejectUnsupportedProviderWithoutCreatingRefundOrCallingStripe() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            paymentId = paymentAttemptRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId).provider(PaymentProvider.PAYPAL).status(PaymentStatus.SUCCEEDED)
                    .providerRef(PROVIDER_PAYMENT_REF).idempotencyKey(paymentIdempotencyKey)
                    .amount(new BigDecimal("246.00")).currency(Currency.MXN).build()).getId();
        });

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund is currently supported only for STRIPE.");
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldRejectCallerTransactionBeforeCreatingRefundOrCallingStripe() {
        Throwable refundFailure = catchThrowable(() -> transactionTemplate.executeWithoutResult(
                transactionStatus -> paymentRefundService.initializeRefund(orderId, paymentId)));

        assertThat(refundFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Refund coordination must run outside a database transaction.");
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReuseOneLocalRefundAndProviderKeyWhenTwoRequestsRunConcurrently() throws Exception {
        respondWithStripeRefund(StripeRefundStatus.SUCCEEDED);
        var refundStart = new CountDownLatch(1);
        var refundExecutor = Executors.newFixedThreadPool(2);

        try {
            var firstRefundFuture = refundExecutor.submit(() -> {
                awaitRefundStart(refundStart);
                return paymentRefundService.initializeRefund(orderId, paymentId);
            });
            var secondRefundFuture = refundExecutor.submit(() -> {
                awaitRefundStart(refundStart);
                return paymentRefundService.initializeRefund(orderId, paymentId);
            });
            refundStart.countDown();
            var firstRefundResponse = firstRefundFuture.get(20, TimeUnit.SECONDS);
            var secondRefundResponse = secondRefundFuture.get(20, TimeUnit.SECONDS);

            assertThat(firstRefundResponse.id()).isEqualTo(secondRefundResponse.id());
            assertThat(firstRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
            assertThat(secondRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
            assertThat(findRefundsForPayment()).hasSize(1);
            assertThat(stripeStub.receivedRequests()).isNotEmpty()
                    .allSatisfy(stripeRequest -> assertThat(stripeRequest.idempotencyKey())
                            .isEqualTo("refund:" + firstRefundResponse.id()));
            assertOriginalPaymentAndOrderUnchanged();
        } finally {
            refundStart.countDown();
            refundExecutor.shutdownNow();
            assertThat(refundExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void awaitRefundStart(CountDownLatch refundStart) throws InterruptedException {
        assertThat(refundStart.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private PaymentRefundEntity readRefund() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            return paymentRefundRepository.findByIdempotencyKey(paymentIdempotencyKey).orElseThrow();
        });
    }

    private List<PaymentRefundEntity> findRefundsForPayment() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            return paymentRefundRepository.findAll().stream()
                    .filter(paymentRefund -> paymentRefund.getPaymentAttempt().getId().equals(paymentId))
                    .toList();
        });
    }

    private void assertOriginalPaymentAndOrderUnchanged() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var paymentAttempt = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(paymentAttempt.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(paymentAttempt.getProviderRef()).isEqualTo(PROVIDER_PAYMENT_REF);
            assertThat(paymentAttempt.getAmount()).isEqualByComparingTo("246.00");
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
        });
    }

    private void respondWithStripeRefund(StripeRefundStatus stripeStatus) {
        stripeStub.respondTo("POST", "/v1/refunds", 200, """
                {
                    "id":"%s",
                    "object":"refund",
                    "status":"%s",
                    "payment_intent":"%s",
                    "amount":24600,
                    "currency":"mxn",
                    "failure_reason":"%s"
                }
                """.formatted(PROVIDER_REFUND_ID, stripeStatus, PROVIDER_PAYMENT_REF, FAILURE_REASON));
    }
}
