package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.CsvSource;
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
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.stripe.exception.InvalidRequestException;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundEntity;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRepository;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.persistence.EntityManager;

@SpringBootTest
@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000"
})
class StripeRefundIntegrationTest extends PostgresContainer {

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

    private final List<UUID> additionalPaymentIds = new ArrayList<>();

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

            var order = OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.MXN)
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
            additionalPaymentIds.reversed().forEach(paymentAttemptRepository::deleteById);
            paymentAttemptRepository.flush();
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            customerRepository.deleteById(customerId);
        });
        additionalPaymentIds.clear();
    }

    @ParameterizedTest
    @CsvSource({ "PENDING,PAID", "REQUIRES_ACTION,PAID", "SUCCEEDED,REFUNDED", "FAILED,PAID", "CANCELLED,PAID" })
    void shouldPersistStripeRefundResultAndKeepOrderConsistent(RefundStatus refundStatus, OrderStatus expectedOrderStatus)
            throws Exception {
        respondWithStripeRefund(refundStatus);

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
        assertOriginalPaymentAndOrderState(expectedOrderStatus);
    }

    @Test
    void shouldPersistFailureReasonReturnedByStripe() {
        respondWithStripeRefund(RefundStatus.FAILED);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.failureReason()).isEqualTo(FAILURE_REASON);
        assertThat(readRefund().getFailureReason()).isEqualTo(FAILURE_REASON);
    }

    @ParameterizedTest
    @CsvSource({ "PENDING,PAID", "REQUIRES_ACTION,PAID", "SUCCEEDED,REFUNDED", "FAILED,PAID", "CANCELLED,PAID" })
    void shouldReuseStoredRefundWithoutAnotherProviderRequest(RefundStatus stripeStatus, OrderStatus expectedOrderStatus) {
        respondWithStripeRefund(stripeStatus);
        var firstRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);
        stripeStub.drainRequests();

        var repeatedRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(repeatedRefundResponse.id()).isEqualTo(firstRefundResponse.id());
        assertThat(repeatedRefundResponse.status()).isEqualTo(firstRefundResponse.status());
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertThat(findRefundsForPayment()).hasSize(1);
        assertOriginalPaymentAndOrderState(expectedOrderStatus);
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

        respondWithStripeRefund(RefundStatus.SUCCEEDED);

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
                    .paymentAttempt(paymentAttempt)
                    .idempotencyKey(paymentIdempotencyKey)
                    .build()).getId();
        });
        respondWithStripeRefund(RefundStatus.SUCCEEDED);

        var paymentRefundResponse = paymentRefundService.initializeRefund(orderId, paymentId);

        assertThat(paymentRefundResponse.id()).isEqualTo(existingRefundId);
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(findRefundsForPayment()).hasSize(1);
    }

    @Test
    void shouldKeepCreatedRefundWhenStripeReturnsUnknownStatus() {
        respondWithStripeRefund(RefundStatus.UNKNOWN);

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(IllegalStateException.class).hasMessage("Unknown refund status.");
        assertThat(readRefund().getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(readRefund().getProviderRefundId()).isNull();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @Test
    void shouldRollBackProviderResultWhenFailureDetailsAreInvalid() {
        stripeStub.respondTo("POST", "/v1/refunds", 200,
                "{\"id\":\"re_refund_confirmed\",\"object\":\"refund\",\"status\":\"failed\","
                        + "\"payment_intent\":\"pi_refund_original\",\"amount\":24600,\"currency\":\"mxn\"}");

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
                    .orderId(orderId)
                    .provider(PaymentProvider.STRIPE)
                    .status(paymentStatus)
                    .idempotencyKey(paymentIdempotencyKey)
                    .amount(new BigDecimal("246.00"))
                    .currency(Currency.MXN)
                    .build()).getId();
        });

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only succeeded payments can be refunded.");
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(paymentStatus);
    }

    @Test
    void shouldKeepPreparedRefundWhenNoGatewaySupportsProviderWithoutCallingStripe() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            paymentId = paymentAttemptRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId)
                    .provider(PaymentProvider.PAYPAL)
                    .status(PaymentStatus.SUCCEEDED)
                    .providerRef(PROVIDER_PAYMENT_REF)
                    .idempotencyKey(paymentIdempotencyKey)
                    .amount(new BigDecimal("246.00"))
                    .currency(Currency.MXN)
                    .build()).getId();
        });

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund provider is not supported: PAYPAL");
        assertThat(findRefundsForPayment()).singleElement().satisfies(paymentRefund -> {
            assertThat(paymentRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
            assertThat(paymentRefund.getProvider()).isEqualTo(PaymentProvider.PAYPAL);
            assertThat(paymentRefund.getProviderRefundId()).isNull();
        });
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
        respondWithStripeRefund(RefundStatus.SUCCEEDED);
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
            assertOriginalPaymentAndOrderState(OrderStatus.REFUNDED);
        } finally {
            refundStart.countDown();
            refundExecutor.shutdownNow();
            assertThat(refundExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "PENDING", "REQUIRES_ACTION" })
    void shouldReadOpenRefundWithoutProviderReferenceWithoutChangingPersistedData(RefundStatus refundStatus) {
        UUID refundId = persistRecoverableRefund(refundStatus);
        var refundBeforeRecovery = readRefund();

        var recoveredRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);

        assertThat(recoveredRefund.getId()).isEqualTo(refundId);
        assertThat(recoveredRefund.getStatus()).isEqualTo(refundStatus);
        assertThat(recoveredRefund.getProviderRefundId()).isNull();
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void shouldReadRecoverableRefundIndependentlyOfProvider(PaymentProvider paymentProvider) {
        replaceOriginalPayment(PaymentStatus.SUCCEEDED, paymentProvider);
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        var refundBeforeRecovery = readRefund();

        var recoveredRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);

        assertThat(recoveredRefund.getProvider()).isEqualTo(paymentProvider);
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldRejectMissingRefundWithoutCreatingOne() {
        UUID missingRefundId = UUID.randomUUID();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, missingRefundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(PaymentRefundNotFoundException.class)
                .hasMessage("Payment refund not found.");
        assertThat(findRefundsForPayment()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @Test
    void shouldRejectRecoveryForDifferentPaymentWithoutChangingRefundAssociation() {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        var refundBeforeRecovery = readRefund();
        UUID anotherPaymentId = UUID.randomUUID();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, anotherPaymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(PaymentNotFoundException.class)
                .hasMessage("Payment ID does not match with persisted refund.");
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @Test
    void shouldRejectRecoveryForDifferentOrderWithoutChangingRefund() {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        var refundBeforeRecovery = readRefund();
        UUID anotherOrderId = UUID.randomUUID();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(anotherOrderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(PaymentNotFoundException.class)
                .hasMessage("Order Id is different from persisted payment.");
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "SUCCEEDED", "FAILED", "CANCELLED" })
    void shouldRejectRecoveryOfTerminalRefundWithoutChangingPersistedState(RefundStatus refundStatus) {
        UUID refundId = persistExistingRefund(refundStatus);
        var refundBeforeRecovery = readRefund();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only 'open' refunds can be recovered.");
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void shouldRejectRecoveryWhenProviderReferenceAlreadyExistsWithoutChangingRefund(RefundStatus refundStatus) {
        UUID refundId = persistExistingRefund(refundStatus);
        var refundBeforeRecovery = readRefund();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund has already a provider refund ID.");
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = "SUCCEEDED", mode = EnumSource.Mode.EXCLUDE)
    void shouldRejectRecoveryWhenOriginalPaymentNoLongerSucceeded(PaymentStatus paymentStatus) {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createQuery(
                "update PaymentAttemptEntity payment set payment.status = :status where payment.id = :paymentId")
                .setParameter("status", paymentStatus)
                .setParameter("paymentId", paymentId)
                .executeUpdate());
        var refundBeforeRecovery = readRefund();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only succeeded payments can be refunded.");
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeRecovery.getVersion());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeRecovery.getUpdatedAt());
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(paymentStatus);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t" })
    void shouldRejectRecoveryWhenOriginalPaymentKeyIsBlankWithoutChangingRefund(String paymentKey) {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createQuery(
                "update PaymentAttemptEntity payment set payment.idempotencyKey = :paymentKey where payment.id = :paymentId")
                .setParameter("paymentKey", paymentKey)
                .setParameter("paymentId", paymentId)
                .executeUpdate());
        var refundBeforeRecovery = readRefund();

        Throwable recoveryFailure = catchThrowable(() -> paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId));

        assertThat(recoveryFailure).isExactlyInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment must have idempotency key.");
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
        assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getIdempotencyKey()).isEqualTo(paymentKey);
    }

    @Test
    void shouldReadSameRefundOnRepeatedRecoveryWithoutCreatingAnotherOperation() {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        var refundBeforeRecovery = readRefund();

        var firstRecoveredRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);
        var repeatedRecoveredRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);

        assertThat(firstRecoveredRefund.getId()).isEqualTo(refundId);
        assertThat(repeatedRecoveredRefund.getId()).isEqualTo(refundId);
        assertRecoveryLeftRefundUnchanged(refundBeforeRecovery);
    }

    @ParameterizedTest
    @CsvSource({ "pi_another,24600,mxn,Refund payment reference does not match.",
            "pi_refund_original,24599,mxn,Refund amount or currency does not match the registered refund.",
            "pi_refund_original,24600,usd,Refund amount or currency does not match the registered refund." })
    void shouldRejectMismatchedProviderResultWithoutChangingPreparedRefund(String providerPaymentRef, long providerAmount, String providerCurrency, String expectedMessage) throws Exception {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        var refundBeforeRequest = readRefund();
        var providerResponse = new ObjectMapper().createObjectNode();
        providerResponse.put("id", PROVIDER_REFUND_ID);
        providerResponse.put("object", "refund");
        providerResponse.put("status", "succeeded");
        providerResponse.put("payment_intent", providerPaymentRef);
        providerResponse.put("amount", providerAmount);
        providerResponse.put("currency", providerCurrency);
        stripeStub.respondTo("POST", "/v1/refunds", 200, providerResponse.toString());

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidPaymentStateException.class).hasMessage(expectedMessage);
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getId()).isEqualTo(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(persistedRefund.getProviderRefundId()).isNull();
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeRequest.getVersion());
        assertOriginalPaymentAndOrderUnchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " ", "\t" })
    void shouldRejectMissingProviderReferenceWithoutChangingPreparedRefund(String providerRefundId) throws Exception {
        UUID refundId = persistRecoverableRefund(RefundStatus.CREATED);
        var refundBeforeRequest = readRefund();
        var providerResponse = new ObjectMapper().createObjectNode();
        providerResponse.put("id", providerRefundId);
        providerResponse.put("object", "refund");
        providerResponse.put("status", "succeeded");
        providerResponse.put("payment_intent", PROVIDER_PAYMENT_REF);
        providerResponse.put("amount", 24600);
        providerResponse.put("currency", "mxn");
        stripeStub.respondTo("POST", "/v1/refunds", 200, providerResponse.toString());

        Throwable refundFailure = catchThrowable(() -> paymentRefundService.initializeRefund(orderId, paymentId));

        assertThat(refundFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund provider reference is required.");
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getId()).isEqualTo(refundId);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.CREATED);
        assertThat(persistedRefund.getProviderRefundId()).isNull();
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeRequest.getVersion());
        assertOriginalPaymentAndOrderUnchanged();
    }

    private UUID persistRecoverableRefund(RefundStatus refundStatus) {
        return transactionTemplate.execute(transactionStatus -> {
            var originalPayment = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var paymentRefund = PaymentRefundEntity.builder()
                    .paymentAttempt(originalPayment)
                    .idempotencyKey(paymentIdempotencyKey)
                    .build();
            UUID refundId = paymentRefundRepository.saveAndFlush(paymentRefund).getId();
            entityManager.createQuery("update PaymentRefundEntity refund set refund.status = :status where refund.id = :refundId")
                    .setParameter("status", refundStatus)
                    .setParameter("refundId", refundId)
                    .executeUpdate();
            entityManager.clear();
            return refundId;
        });
    }

    private void assertRecoveryLeftRefundUnchanged(PaymentRefundEntity refundBeforeRecovery) {
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getId()).isEqualTo(refundBeforeRecovery.getId());
        assertThat(persistedRefund.getPaymentAttempt().getId()).isEqualTo(paymentId);
        assertThat(persistedRefund.getStatus()).isEqualTo(refundBeforeRecovery.getStatus());
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(refundBeforeRecovery.getProviderRefundId());
        assertThat(persistedRefund.getFailureReason()).isEqualTo(refundBeforeRecovery.getFailureReason());
        assertThat(persistedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(persistedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(persistedRefund.getCreatedAt()).isEqualTo(refundBeforeRecovery.getCreatedAt());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeRecovery.getUpdatedAt());
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeRecovery.getVersion());
        assertThat(findRefundsForPayment()).hasSize(1);
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertOriginalPaymentAndOrderUnchanged();
    }

    private UUID persistExistingRefund(RefundStatus refundStatus) {
        return transactionTemplate.execute(transactionStatus -> {
            var paymentAttempt = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var paymentRefund = PaymentRefundEntity.builder()
                    .paymentAttempt(paymentAttempt)
                    .idempotencyKey(paymentIdempotencyKey)
                    .build();
            switch (refundStatus) {
                case CREATED -> {
                }
                case PENDING -> paymentRefund.markAsPending(PROVIDER_REFUND_ID);
                case REQUIRES_ACTION -> paymentRefund.markAsRequiresAction(PROVIDER_REFUND_ID);
                case SUCCEEDED -> paymentRefund.markAsSucceeded(PROVIDER_REFUND_ID);
                case FAILED -> paymentRefund.markAsFailed(PROVIDER_REFUND_ID, FAILURE_REASON);
                case CANCELLED -> paymentRefund.markAsCancelled(PROVIDER_REFUND_ID);
                default -> throw new IllegalArgumentException("Unsupported refund status for test data.");
            }
            return paymentRefundRepository.saveAndFlush(paymentRefund).getId();
        });
    }

    private void replaceOriginalPayment(PaymentStatus paymentStatus, PaymentProvider paymentProvider) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            paymentId = paymentAttemptRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId)
                    .provider(paymentProvider)
                    .providerRef(PROVIDER_PAYMENT_REF)
                    .status(paymentStatus)
                    .idempotencyKey(paymentIdempotencyKey)
                    .amount(new BigDecimal("246.00"))
                    .currency(Currency.MXN)
                    .build()).getId();
        });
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
        assertOriginalPaymentAndOrderState(OrderStatus.PAID);
    }

    private void assertOriginalPaymentAndOrderState(OrderStatus expectedOrderStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            var paymentAttempt = paymentAttemptRepository.findById(paymentId).orElseThrow();
            var order = orderRepository.findById(orderId).orElseThrow();
            assertThat(paymentAttempt.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(paymentAttempt.getProviderRef()).isEqualTo(PROVIDER_PAYMENT_REF);
            assertThat(paymentAttempt.getAmount()).isEqualByComparingTo("246.00");
            assertThat(order.getStatus()).isEqualTo(expectedOrderStatus);
            assertThat(order.getAmountTotal()).isEqualByComparingTo("246.00");
        });
    }

    private void respondWithStripeRefund(RefundStatus stripeStatus) {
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
