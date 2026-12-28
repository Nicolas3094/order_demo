package com.orders.messages.orders_demo.app.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentFailedRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

import jakarta.persistence.OptimisticLockException;

@SpringBootTest
class PaymentIdempotencyConcurrencyIntegrationTest extends PostgresContainer {

    @Autowired
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Autowired
    private PaymentAttemptCreationService paymentAttemptCreationService;
    @MockitoSpyBean
    private PaymentAttemptRepository paymentRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private ProductRepository productRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final List<UUID> orderIds = new ArrayList<>();
    private final List<UUID> customerIds = new ArrayList<>();
    private final List<UUID> productIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(status -> {
            orderIds.forEach(orderId -> paymentRepository.deleteAll(paymentRepository.findByOrderId(orderId)));
            paymentRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            productIds.forEach(productRepository::deleteById);
            productRepository.flush();
        });
    }

    @ParameterizedTest
    @ValueSource(longs = { 2, 5 })
    void shouldReturnSamePaymentForConcurrentCreationRequestsWithSameIdempotencyKeyAndReserveStockOnce(
            long initialStock)
            throws Exception {
        UUID productId = persistProduct(initialStock);
        UUID orderId = persistOrder(productId);
        Long initialOrderVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        var createPaymentRequest = createPaymentRequest();
        synchronizeInitialIdempotencyReads(createPaymentRequest.idempotencyKey());

        var creationResults = performConcurrently(
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest),
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        var creationResponses = requireSuccessfulResponses(creationResults);
        var persistedPayments = paymentRepository.findByOrderId(orderId);
        assertThat(persistedPayments).hasSize(1);
        var createdPayment = persistedPayments.get(0);
        assertThat(creationResponses).extracting(PaymentAttemptResponse::id).containsOnly(createdPayment.getId());
        assertThat(creationResponses).extracting(PaymentAttemptResponse::orderId).containsOnly(orderId);
        assertThat(creationResponses).extracting(PaymentAttemptResponse::status).containsOnly(PaymentStatus.CREATED);
        assertThat(creationResponses).extracting(PaymentAttemptResponse::provider).containsOnly(PaymentProvider.STRIPE);
        assertThat(creationResponses).extracting(PaymentAttemptResponse::idempotencyKey)
                .containsOnly(createPaymentRequest.idempotencyKey());
        assertThat(createdPayment.getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(createdPayment.getIdempotencyKey()).isEqualTo(createPaymentRequest.idempotencyKey());
        assertThat(createdPayment.getAmount()).isEqualByComparingTo("200.00");
        assertThat(createdPayment.getVersion()).isZero();
        assertThat(paymentRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey()).orElseThrow().getId())
                .isEqualTo(createdPayment.getId());
        var processingOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(processingOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(processingOrder.getVersion()).isEqualTo(initialOrderVersion + 1);
        assertThat(processingOrder.getAmountTotal()).isEqualByComparingTo("200.00");
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(initialStock - 2);
    }

    @Test
    void shouldRejectConcurrentKeyReuseForAnotherOrderWithoutReturningOrReservingItsPayment() throws Exception {
        UUID productId = persistProduct();
        UUID firstOrderId = persistOrder(productId);
        UUID secondOrderId = persistOrder(productId);
        var createPaymentRequest = createPaymentRequest();
        synchronizeInitialIdempotencyReads(createPaymentRequest.idempotencyKey());

        var creationResults = performConcurrently(
                () -> paymentAttemptCreationService.createPaymentAttempt(firstOrderId, createPaymentRequest),
                () -> paymentAttemptCreationService.createPaymentAttempt(secondOrderId, createPaymentRequest));

        var createdPaymentResponse = requireSingleSuccessfulResponse(creationResults);
        UUID rejectedOrderId = List.of(firstOrderId, secondOrderId).stream()
                .filter(candidateOrderId -> !candidateOrderId.equals(createdPaymentResponse.orderId()))
                .findFirst().orElseThrow();
        assertThat(requireSingleFailure(creationResults))
                .isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Requested order ID " + rejectedOrderId + " is not equal to payment's order "
                        + createdPaymentResponse.orderId() + ".");
        var persistedPayments = new ArrayList<>(paymentRepository.findByOrderId(firstOrderId));
        persistedPayments.addAll(paymentRepository.findByOrderId(secondOrderId));
        assertThat(persistedPayments).hasSize(1);
        var createdPayment = persistedPayments.get(0);
        assertThat(createdPaymentResponse.id()).isEqualTo(createdPayment.getId());
        assertThat(createdPaymentResponse.orderId()).isEqualTo(createdPayment.getOrderId());
        assertThat(createdPayment.getIdempotencyKey()).isEqualTo(createPaymentRequest.idempotencyKey());
        assertThat(createdPayment.getStatus()).isEqualTo(PaymentStatus.CREATED);
        var persistedOrders = orderRepository.findAllById(List.of(firstOrderId, secondOrderId));
        assertThat(persistedOrders).extracting(OrderEntity::getStatus)
                .containsExactlyInAnyOrder(OrderStatus.PAYMENT_IN_PROGRESS, OrderStatus.PENDING_PAYMENT);
        var processingOrder = persistedOrders.stream()
                .filter(order -> order.getStatus() == OrderStatus.PAYMENT_IN_PROGRESS).findFirst().orElseThrow();
        var rejectedOrder = persistedOrders.stream()
                .filter(order -> order.getStatus() == OrderStatus.PENDING_PAYMENT).findFirst().orElseThrow();
        assertThat(processingOrder.getId()).isEqualTo(createdPayment.getOrderId());
        assertThat(processingOrder.getVersion()).isEqualTo(1L);
        assertThat(rejectedOrder.getVersion()).isZero();
        assertThat(paymentRepository.findByOrderId(rejectedOrder.getId())).isEmpty();
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(3L);
    }

    @Test
    void shouldAcceptConcurrentIdenticalSuccessNotificationsAndMarkOrderPaidOnce() throws Exception {
        UUID productId = persistProduct();
        UUID orderId = persistOrder(productId);
        UUID paymentId = createProcessingPayment(orderId);
        Long initialPaymentVersion = paymentRepository.findById(paymentId).orElseThrow().getVersion();
        Long initialOrderVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        String providerReference = "identical-success-ref";
        synchronizeInitialPaymentReads(paymentId);

        var successResults = performConcurrently(
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, providerReference),
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, providerReference));

        var successResponses = requireSuccessfulResponses(successResults);
        assertThat(successResponses).extracting(PaymentAttemptResponse::id).containsOnly(paymentId);
        assertThat(successResponses).extracting(PaymentAttemptResponse::status).containsOnly(PaymentStatus.SUCCEEDED);
        assertThat(successResponses).extracting(PaymentAttemptResponse::providerRef)
                .containsOnly(providerReference);
        var succeededPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(succeededPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(succeededPayment.getProviderRef()).isEqualTo(providerReference);
        assertThat(succeededPayment.getVersion()).isEqualTo(initialPaymentVersion + 1);
        assertThat(succeededPayment.getAmount()).isEqualByComparingTo("200.00");
        var paidOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(paidOrder.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(paidOrder.getVersion()).isEqualTo(initialOrderVersion + 1);
        assertThat(paidOrder.getAmountTotal()).isEqualByComparingTo("200.00");
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(3L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldAcceptConcurrentIdenticalFailureNotificationsAndRestoreStockOnce() throws Exception {
        UUID productId = persistProduct();
        UUID orderId = persistOrder(productId);
        UUID paymentId = createProcessingPayment(orderId);
        Long initialPaymentVersion = paymentRepository.findById(paymentId).orElseThrow().getVersion();
        Long initialOrderVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        var paymentFailedRequest = new PaymentFailedRequest(402, "Declined");
        synchronizeInitialPaymentReads(paymentId);

        var failureResults = performConcurrently(
                () -> paymentAttemptTransitionService.markAsFailed(
                        orderId, paymentId, paymentFailedRequest.code(), paymentFailedRequest.errorMessage()),
                () -> paymentAttemptTransitionService.markAsFailed(
                        orderId, paymentId, paymentFailedRequest.code(), paymentFailedRequest.errorMessage()));

        var failureResponses = requireSuccessfulResponses(failureResults);
        assertThat(failureResponses).extracting(PaymentAttemptResponse::id).containsOnly(paymentId);
        assertThat(failureResponses).extracting(PaymentAttemptResponse::status).containsOnly(PaymentStatus.FAILED);
        assertThat(failureResponses).extracting(PaymentAttemptResponse::failureCode)
                .containsOnly(paymentFailedRequest.code());
        assertThat(failureResponses).extracting(PaymentAttemptResponse::failureMessage)
                .containsOnly(paymentFailedRequest.errorMessage());
        var failedPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(failedPayment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(failedPayment.getFailureCode()).isEqualTo(paymentFailedRequest.code());
        assertThat(failedPayment.getFailureMessage()).isEqualTo(paymentFailedRequest.errorMessage());
        assertThat(failedPayment.getVersion()).isEqualTo(initialPaymentVersion + 1);
        assertThat(failedPayment.getAmount()).isEqualByComparingTo("200.00");
        var pendingOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(pendingOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(pendingOrder.getVersion()).isEqualTo(initialOrderVersion + 1);
        assertThat(pendingOrder.getAmountTotal()).isEqualByComparingTo("200.00");
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(5L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRejectConcurrentSuccessWithDifferentReferencesWithoutOverwritingCommittedResult() throws Exception {
        UUID productId = persistProduct();
        UUID orderId = persistOrder(productId);
        UUID paymentId = createProcessingPayment(orderId);
        Long initialPaymentVersion = paymentRepository.findById(paymentId).orElseThrow().getVersion();
        Long initialOrderVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        String firstProviderReference = "first-success-ref";
        String secondProviderReference = "second-success-ref";
        synchronizeInitialPaymentReads(paymentId);

        var successResults = performConcurrently(
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, firstProviderReference),
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, secondProviderReference));

        var succeededPaymentResponse = requireSingleSuccessfulResponse(successResults);
        assertThat(requireSingleFailure(successResults)).isInstanceOfAny(
                OptimisticLockingFailureException.class, OptimisticLockException.class,
                InvalidOrderStateException.class, InvalidPaymentStateException.class);
        var succeededPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(succeededPaymentResponse.id()).isEqualTo(paymentId);
        assertThat(succeededPaymentResponse.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(succeededPayment.getProviderRef()).isIn(firstProviderReference,
                secondProviderReference);
        assertThat(succeededPayment.getProviderRef()).isEqualTo(succeededPaymentResponse.providerRef());
        assertThat(succeededPayment.getVersion()).isEqualTo(initialPaymentVersion + 1);
        var paidOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(paidOrder.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(paidOrder.getVersion()).isEqualTo(initialOrderVersion + 1);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(3L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRejectConcurrentFailureWithDifferentDetailsWithoutRestoringStockTwice() throws Exception {
        UUID productId = persistProduct();
        UUID orderId = persistOrder(productId);
        UUID paymentId = createProcessingPayment(orderId);
        Long initialPaymentVersion = paymentRepository.findById(paymentId).orElseThrow().getVersion();
        Long initialOrderVersion = orderRepository.findById(orderId).orElseThrow().getVersion();
        var firstFailureRequest = new PaymentFailedRequest(402, "Declined");
        var secondFailureRequest = new PaymentFailedRequest(500, "Server error");
        var expectedFailureMessages = Map.of(402, "Declined", 500, "Server error");
        synchronizeInitialPaymentReads(paymentId);

        var failureResults = performConcurrently(
                () -> paymentAttemptTransitionService.markAsFailed(
                        orderId, paymentId, firstFailureRequest.code(), firstFailureRequest.errorMessage()),
                () -> paymentAttemptTransitionService.markAsFailed(
                        orderId, paymentId, secondFailureRequest.code(), secondFailureRequest.errorMessage()));

        var failedPaymentResponse = requireSingleSuccessfulResponse(failureResults);
        assertThat(requireSingleFailure(failureResults)).isInstanceOfAny(
                OptimisticLockingFailureException.class, OptimisticLockException.class,
                InvalidOrderStateException.class, InvalidPaymentStateException.class);
        var failedPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(failedPaymentResponse.id()).isEqualTo(paymentId);
        assertThat(failedPaymentResponse.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(failedPayment.getFailureCode()).isIn(402, 500);
        assertThat(failedPayment.getFailureCode()).isEqualTo(failedPaymentResponse.failureCode());
        assertThat(failedPayment.getFailureMessage()).isEqualTo(failedPaymentResponse.failureMessage());
        assertThat(failedPayment.getFailureMessage())
                .isEqualTo(expectedFailureMessages.get(failedPayment.getFailureCode()));
        assertThat(failedPayment.getVersion()).isEqualTo(initialPaymentVersion + 1);
        var pendingOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(pendingOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(pendingOrder.getVersion()).isEqualTo(initialOrderVersion + 1);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(5L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    private void synchronizeInitialIdempotencyReads(String idempotencyKey) {
        var initialReads = new CountDownLatch(2);
        // Keep the real repository read; only coordinate when the callers continue.
        var originalRepositoryAnswer = mockingDetails(paymentRepository).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            var paymentSnapshot = originalRepositoryAnswer.answer(invocation);
            awaitInitialReads(initialReads);
            return paymentSnapshot;
        }).when(paymentRepository).findByIdempotencyKey(idempotencyKey);
    }

    private void synchronizeInitialPaymentReads(UUID paymentId) {
        var initialReads = new CountDownLatch(2);
        // Keep the real repository read; only coordinate when the callers continue.
        var originalRepositoryAnswer = mockingDetails(paymentRepository).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            var paymentSnapshot = originalRepositoryAnswer.answer(invocation);
            awaitInitialReads(initialReads);
            return paymentSnapshot;
        }).when(paymentRepository).findById(paymentId);
    }

    private void awaitInitialReads(CountDownLatch initialReads) {
        // Both transactions must read the initial state before either can continue.
        // Once released, retries can read without waiting again.
        initialReads.countDown();
        try {
            assertThat(initialReads.await(10, TimeUnit.SECONDS)).as("Both requests must read before either continues")
                    .isTrue();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Concurrent payment request interrupted", interruptedException);
        }
    }

    private List<ConcurrentPaymentResult> performConcurrently(
            Callable<PaymentAttemptResponse> firstOperation,
            Callable<PaymentAttemptResponse> secondOperation) throws Exception {
        var paymentExecutor = Executors.newFixedThreadPool(2);
        try {
            var firstOperationFuture = paymentExecutor.submit(() -> capturePaymentResult(firstOperation));
            var secondOperationFuture = paymentExecutor.submit(() -> capturePaymentResult(secondOperation));
            return List.of(firstOperationFuture.get(20, TimeUnit.SECONDS),
                    secondOperationFuture.get(20, TimeUnit.SECONDS));
        } finally {
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private ConcurrentPaymentResult capturePaymentResult(Callable<PaymentAttemptResponse> paymentOperation)
            throws Exception {
        try {
            return new ConcurrentPaymentResult(paymentOperation.call(), null);
        } catch (InvalidPaymentStateException | InvalidOrderStateException
                | OptimisticLockingFailureException | OptimisticLockException paymentConflict) {
            return new ConcurrentPaymentResult(null, paymentConflict);
        }
    }

    private List<PaymentAttemptResponse> requireSuccessfulResponses(List<ConcurrentPaymentResult> paymentResults) {
        assertThat(paymentResults).extracting(ConcurrentPaymentResult::failure).containsOnlyNulls();
        return paymentResults.stream().map(ConcurrentPaymentResult::response).toList();
    }

    private PaymentAttemptResponse requireSingleSuccessfulResponse(List<ConcurrentPaymentResult> paymentResults) {
        var successfulResponses = paymentResults.stream()
                .map(ConcurrentPaymentResult::response).filter(Objects::nonNull).toList();
        assertThat(successfulResponses).hasSize(1);
        return successfulResponses.getFirst();
    }

    private RuntimeException requireSingleFailure(List<ConcurrentPaymentResult> paymentResults) {
        var paymentConflicts = paymentResults.stream()
                .map(ConcurrentPaymentResult::failure).filter(Objects::nonNull).toList();
        assertThat(paymentConflicts).hasSize(1);
        return paymentConflicts.getFirst();
    }

    private record ConcurrentPaymentResult(PaymentAttemptResponse response, RuntimeException failure) {
    }

    private UUID createProcessingPayment(UUID orderId) {
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        paymentAttemptTransitionService.startProcessing(orderId, createdPaymentResponse.id());
        return createdPaymentResponse.id();
    }

    private CreatePaymentAttemptRequest createPaymentRequest() {
        return new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
    }

    private UUID persistProduct() {
        return persistProduct(5L);
    }

    private UUID persistProduct(long initialStock) {
        var savedProduct = productRepository.saveAndFlush(ProductEntity.builder()
                .sku(UUID.randomUUID().toString()).name("Product").price(new BigDecimal("100.00"))
                .quantity(initialStock).build());
        productIds.add(savedProduct.getId());
        return savedProduct.getId();
    }

    private UUID persistOrder(UUID productId) {
        return transactionTemplate.execute(status -> {
            var savedCustomer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Customer"));
            customerIds.add(savedCustomer.getId());
            var product = productRepository.findById(productId).orElseThrow();
            var orderItem = OrderItemEntity.builder().sku(product.getSku())
                    .unitPrice(new BigDecimal("100.00")).quantity(2L).build();
            var savedOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(savedCustomer.getId()).addItem(orderItem).build());
            orderIds.add(savedOrder.getId());
            return savedOrder.getId();
        });
    }
}
