package com.orders.messages.orders_demo.app.payment.internal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import jakarta.persistence.OptimisticLockException;
import org.springframework.dao.OptimisticLockingFailureException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DataIntegrityViolationException;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderItemEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InvalidProductException;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InsufficientStockException;
import com.orders.messages.orders_demo.app.product.internal.exceptions.ProductNotFoundException;

class PaymentStockReservationIntegrationTest extends PostgresContainer {
    @Autowired
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Autowired
    private PaymentAttemptCreationService paymentAttemptCreationService;
    @Autowired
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
            orderIds.forEach(id -> paymentRepository.deleteAll(paymentRepository.findByOrderId(id)));
            paymentRepository.flush();
            orderIds.forEach(orderRepository::deleteById);
            orderRepository.flush();
            customerIds.forEach(customerRepository::deleteById);
            customerRepository.flush();
            productIds.forEach(productRepository::deleteById);
            productRepository.flush();
        });
    }

    @Test
    void shouldReserveStockOnceWhenPaymentCreationIsRetriedWithSameKey() {
        UUID productId = persistProduct("SKU-A", 5L);
        UUID orderId = persistOrder("SKU-A", 2L);
        var createPaymentRequest = createPaymentRequest();

        var firstPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest);
        var repeatedPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest);

        assertThat(repeatedPaymentResponse.id()).isEqualTo(firstPaymentResponse.id());
        assertThat(readAvailableStock(productId)).isEqualTo(3L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
    }

    @Test
    void shouldRejectCheckoutWhenStockWasConsumedAfterAddingItems() {
        UUID productId = persistProduct("SKU-A", 1L);
        UUID orderId = persistOrder("SKU-A", 2L);

        assertThatThrownBy(() -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest()))
                .isInstanceOf(InvalidProductException.class);

        assertThat(readAvailableStock(productId)).isEqualTo(1L);
        assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldRollBackAllReservationsWhenOneProductHasInsufficientStock() {
        UUID firstProductId = persistProduct("SKU-A", 5L);
        UUID secondProductId = persistProduct("SKU-B", 1L);
        UUID orderId = persistOrder("SKU-A", 2L);
        transactionTemplate.executeWithoutResult(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            persistedOrder.addItem(createOrderItem("SKU-B", 2L));
            orderRepository.saveAndFlush(persistedOrder);
        });

        assertThatThrownBy(() -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest()))
                .isInstanceOf(InvalidProductException.class);

        assertThat(readAvailableStock(firstProductId)).isEqualTo(5L);
        assertThat(readAvailableStock(secondProductId)).isEqualTo(1L);
        assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldRollBackStockReservationWhenCallerFails() {
        UUID productId = persistProduct("SKU-A", 5L);
        UUID orderId = persistOrder("SKU-A", 2L);

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest());
            entityManager.flush();
            entityManager.clear();
            assertThat(readAvailableStock(productId)).isEqualTo(3L);
            throw new IllegalStateException("Caller failed");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller failed");

        assertThat(readAvailableStock(productId)).isEqualTo(5L);
        assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void shouldReleaseReservationOnFailure() {
        // Existing active attempt with two units already reserved: available stock is
        // three.
        UUID productId = persistProduct("SKU-A", 3L);
        UUID orderId = persistOrder("SKU-A", 2L);
        UUID paymentId = persistReservedPayment(orderId);

        paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");
        paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");

        assertThat(readAvailableStock(productId)).isEqualTo(5L);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
    }

    @Test
    void shouldReleaseReservationOnCancellation() {
        // Existing active attempt with two units already reserved: available stock is
        // three.
        UUID productId = persistProduct("SKU-A", 3L);
        UUID orderId = persistOrder("SKU-A", 2L);
        UUID paymentId = persistReservedPayment(orderId);

        paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);

        assertThat(readAvailableStock(productId)).isEqualTo(5L);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
    }

    @Test
    void shouldKeepReservationOnSuccess() {
        // Existing active attempt with two units already reserved: available stock is
        // three.
        UUID productId = persistProduct("SKU-A", 3L);
        UUID orderId = persistOrder("SKU-A", 2L);
        UUID paymentId = persistReservedPayment(orderId);

        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "ref-stock");
        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "ref-stock");

        assertThat(readAvailableStock(productId)).isEqualTo(3L);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
    }

    @Test
    void shouldReserveEveryProductAndUsePersistedOrderTotal() {
        UUID firstProductId = persistProduct("SKU-FIRST", 5L);
        UUID secondProductId = persistProduct("SKU-SECOND", 7L);
        UUID orderId = persistOrder("SKU-FIRST", 2L);
        transactionTemplate.executeWithoutResult(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            persistedOrder.addItem(createOrderItem("SKU-SECOND", 3L));
            orderRepository.saveAndFlush(persistedOrder);
        });
        var createPaymentRequest = createPaymentRequest();

        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest);

        assertThat(createdPaymentResponse.amount()).isEqualByComparingTo("500.00");
        assertThat(readAvailableStock(firstProductId)).isEqualTo(3L);
        assertThat(readAvailableStock(secondProductId)).isEqualTo(4L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRollBackReservationAndOrderStateWhenSavingPaymentFails() {
        UUID productId = persistProduct("SKU-SAVE-FAILURE", 5L);
        UUID orderId = persistOrder("SKU-SAVE-FAILURE", 2L);
        // The database column is limited to 64 characters; force failure after
        // reservation.
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, "K".repeat(65));
        Long initialOrderVersion = orderRepository.findById(orderId).orElseThrow().getVersion();

        assertThatThrownBy(() -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(readAvailableStock(productId)).isEqualTo(5L);
        assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
        var persistedOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(persistedOrder.getVersion()).isEqualTo(initialOrderVersion);
    }

    @Test
    void shouldAllowOnlyOneCheckoutWhenTwoOrdersCompeteForInsufficientSharedStock() throws Exception {
        // Un producto con tres unidades y dos carritos que quieren dos cada uno.
        UUID productId = persistProduct("SKU-CONCURRENT", 3L);
        UUID firstOrderId = persistOrder("SKU-CONCURRENT", 2L);
        UUID secondOrderId = persistOrder("SKU-CONCURRENT", 2L);
        var productReadBarrier = new CyclicBarrier(2);
        var checkoutExecutor = Executors.newFixedThreadPool(2);

        try {
            // Cada tarea simula un cliente distinto intentando pagar.
            var firstCheckoutFuture = checkoutExecutor.submit(
                    () -> tryCreatingPayment(productId, firstOrderId, productReadBarrier));
            var secondCheckoutFuture = checkoutExecutor.submit(
                    () -> tryCreatingPayment(productId, secondOrderId, productReadBarrier));

            boolean firstCheckoutSucceeded = firstCheckoutFuture.get(20, TimeUnit.SECONDS);
            boolean secondCheckoutSucceeded = secondCheckoutFuture.get(20, TimeUnit.SECONDS);

            // No importa cuál ganó: una compra debe funcionar y la otra debe rechazarse.
            assertThat(List.of(firstCheckoutSucceeded, secondCheckoutSucceeded))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(readAvailableStock(productId)).isEqualTo(1L);

            var persistedOrders = orderRepository.findAllById(List.of(firstOrderId, secondOrderId));
            assertThat(persistedOrders).extracting(OrderEntity::getStatus)
                    .containsExactlyInAnyOrder(OrderStatus.PAYMENT_IN_PROGRESS, OrderStatus.PENDING_PAYMENT);

            var persistedPayments = new ArrayList<>(paymentRepository.findByOrderId(firstOrderId));
            persistedPayments.addAll(paymentRepository.findByOrderId(secondOrderId));
            assertThat(persistedPayments).hasSize(1);
            var persistedPayment = persistedPayments.get(0);
            assertThat(persistedPayment.getAmount()).isEqualByComparingTo("200.00");
            assertThat(orderRepository.findById(persistedPayment.getOrderId()).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        } finally {
            checkoutExecutor.shutdownNow();
            assertThat(checkoutExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldAllowBothCheckoutsWhenSharedStockIsEnough() throws Exception {
        UUID productId = persistProduct("SKU-CONCURRENT-ENOUGH", 4L);
        UUID firstOrderId = persistOrder("SKU-CONCURRENT-ENOUGH", 2L);
        UUID secondOrderId = persistOrder("SKU-CONCURRENT-ENOUGH", 2L);
        var productReadBarrier = new CyclicBarrier(2);
        var checkoutExecutor = Executors.newFixedThreadPool(2);

        try {
            var firstCheckoutFuture = checkoutExecutor.submit(
                    () -> tryCreatingPayment(productId, firstOrderId, productReadBarrier));
            var secondCheckoutFuture = checkoutExecutor.submit(
                    () -> tryCreatingPayment(productId, secondOrderId, productReadBarrier));

            assertThat(firstCheckoutFuture.get(20, TimeUnit.SECONDS)).isTrue();
            assertThat(secondCheckoutFuture.get(20, TimeUnit.SECONDS)).isTrue();
            assertThat(readAvailableStock(productId)).isZero();
            assertThat(paymentRepository.findByOrderId(firstOrderId)).hasSize(1);
            assertThat(paymentRepository.findByOrderId(secondOrderId)).hasSize(1);
            assertThat(orderRepository.findAllById(List.of(firstOrderId, secondOrderId)))
                    .extracting(OrderEntity::getStatus)
                    .containsExactly(OrderStatus.PAYMENT_IN_PROGRESS, OrderStatus.PAYMENT_IN_PROGRESS);
        } finally {
            checkoutExecutor.shutdownNow();
            assertThat(checkoutExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectStaleProcessingWhenPaymentIsCancelledConcurrentlyWithoutReservingStockAgain() throws Exception {
        UUID productId = persistProduct("SKU-PAYMENT-RACE", 5L);
        UUID orderId = persistOrder("SKU-PAYMENT-RACE", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        assertThat(readAvailableStock(productId)).isEqualTo(3L);

        var paymentSnapshotRead = new CountDownLatch(1);
        var cancellationCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var processingFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                // Carga ambos objetos antes de que la otra transacción los modifique.
                var paymentBeforeCancellation = paymentRepository.findById(paymentId).orElseThrow();
                var orderBeforeCancellation = orderRepository.findById(orderId).orElseThrow();
                assertThat(paymentBeforeCancellation.getStatus()).isEqualTo(PaymentStatus.CREATED);
                assertThat(orderBeforeCancellation.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                paymentSnapshotRead.countDown();
                awaitPaymentSignal(cancellationCommitted, "Cancellation must commit before processing is attempted");

                // @Version debe rechazar la escritura aunque los objetos conserven el estado anterior.
                paymentAttemptTransitionService.startProcessing(orderId, paymentId);
                entityManager.flush();
            }));
            awaitPaymentSignal(paymentSnapshotRead, "Payment and order must be read before cancellation");

            paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
            cancellationCommitted.countDown();

            Throwable processingFailure = catchThrowable(() -> processingFuture.get(20, TimeUnit.SECONDS));

            assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus())
                    .as("A stale processing update must not overwrite the committed cancellation")
                    .isEqualTo(PaymentStatus.CANCELLED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
            assertPaymentOptimisticLockFailure(processingFailure);
        } finally {
            cancellationCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectRepeatedCancellationWithoutReleasingReservedStockTwice() {
        UUID productId = persistProduct("SKU-REPEATED-CANCELLATION", 5L);
        UUID orderId = persistOrder("SKU-REPEATED-CANCELLATION", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);

        assertThatThrownBy(() -> paymentAttemptTransitionService.markAsCancelled(orderId, paymentId))
                .isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Only created or processing payments can be cancelled.");

        assertThat(readAvailableStock(productId)).isEqualTo(5L);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldRollBackCancellationAndStockRestorationWhenCallerFails() {
        UUID productId = persistProduct("SKU-CANCELLATION-ROLLBACK", 5L);
        UUID orderId = persistOrder("SKU-CANCELLATION-ROLLBACK", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
            entityManager.flush();
            entityManager.clear();
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.CANCELLED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            throw new IllegalStateException("Caller failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller failed.");

        assertThat(readAvailableStock(productId)).isEqualTo(3L);
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
    }

    @Test
    void shouldRollBackCancellationWhenReservedProductNoLongerExists() {
        UUID productId = persistProduct("SKU-MISSING-ON-CANCEL", 5L);
        UUID orderId = persistOrder("SKU-MISSING-ON-CANCEL", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        productRepository.deleteById(productId);

        assertThatThrownBy(() -> paymentAttemptTransitionService.markAsCancelled(orderId, paymentId))
                .isInstanceOf(ProductNotFoundException.class);

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(productRepository.findById(productId)).isEmpty();
    }

    @Test
    void shouldRejectStaleCancellationAfterProcessingCommitsAndAllowFreshRetry() throws Exception {
        UUID productId = persistProduct("SKU-PROCESSING-FIRST", 5L);
        UUID orderId = persistOrder("SKU-PROCESSING-FIRST", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        Long initialPaymentVersion = paymentRepository.findById(paymentId).orElseThrow().getVersion();
        var cancellationSnapshotRead = new CountDownLatch(1);
        var processingCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var cancellationFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var paymentBeforeProcessing = paymentRepository.findById(paymentId).orElseThrow();
                assertThat(paymentBeforeProcessing.getStatus()).isEqualTo(PaymentStatus.CREATED);
                cancellationSnapshotRead.countDown();
                awaitPaymentSignal(processingCommitted, "Processing must commit before cancellation is attempted");
                paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
                entityManager.flush();
            }));
            awaitPaymentSignal(cancellationSnapshotRead, "Payment must be read before processing starts");

            paymentAttemptTransitionService.startProcessing(orderId, paymentId);
            processingCommitted.countDown();
            Throwable cancellationFailure = catchThrowable(() -> cancellationFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(cancellationFailure);
            var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
            assertThat(processingPayment.getVersion()).isEqualTo(initialPaymentVersion + 1);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
            assertThat(readAvailableStock(productId)).isEqualTo(3L);

            var cancelledPaymentResponse = paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);

            assertThat(cancelledPaymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            processingCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectStaleSuccessAfterCancellationCommitsAndKeepRestoredStock() throws Exception {
        UUID productId = persistProduct("SKU-CANCEL-BEFORE-SUCCESS", 5L);
        UUID orderId = persistOrder("SKU-CANCEL-BEFORE-SUCCESS", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        var successSnapshotRead = new CountDownLatch(1);
        var cancellationCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var successFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var paymentBeforeCancellation = paymentRepository.findById(paymentId).orElseThrow();
                var orderBeforeCancellation = orderRepository.findById(orderId).orElseThrow();
                assertThat(paymentBeforeCancellation.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                assertThat(orderBeforeCancellation.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                successSnapshotRead.countDown();
                awaitPaymentSignal(cancellationCommitted, "Cancellation must commit before success is attempted");

                paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "stale-success-ref");
                entityManager.flush();
            }));
            awaitPaymentSignal(successSnapshotRead, "Payment and order must be read before cancellation");

            paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
            cancellationCommitted.countDown();
            Throwable successFailure = catchThrowable(() -> successFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(successFailure);
            var cancelledPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(cancelledPayment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(cancelledPayment.getProviderRef()).isNull();
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            cancellationCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectStaleCancellationAfterSuccessCommitsAndKeepReservedStock() throws Exception {
        UUID productId = persistProduct("SKU-SUCCESS-BEFORE-CANCEL", 5L);
        UUID orderId = persistOrder("SKU-SUCCESS-BEFORE-CANCEL", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        var cancellationSnapshotRead = new CountDownLatch(1);
        var successCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var cancellationFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var paymentBeforeSuccess = paymentRepository.findById(paymentId).orElseThrow();
                var orderBeforeSuccess = orderRepository.findById(orderId).orElseThrow();
                assertThat(paymentBeforeSuccess.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                assertThat(orderBeforeSuccess.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                cancellationSnapshotRead.countDown();
                awaitPaymentSignal(successCommitted, "Success must commit before cancellation is attempted");

                paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
                entityManager.flush();
            }));
            awaitPaymentSignal(cancellationSnapshotRead, "Payment and order must be read before success");

            paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "committed-success-ref");
            successCommitted.countDown();
            Throwable cancellationFailure = catchThrowable(() -> cancellationFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(cancellationFailure);
            var succeededPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(succeededPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(succeededPayment.getProviderRef()).isEqualTo("committed-success-ref");
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(readAvailableStock(productId)).isEqualTo(3L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            successCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldKeepProcessingPaymentAndReservedStockWhenSuccessReferenceCannotBePersisted() {
        UUID productId = persistProduct("SKU-INVALID-SUCCESS-REF", 5L);
        UUID orderId = persistOrder("SKU-INVALID-SUCCESS-REF", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);

        assertThatThrownBy(() -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "R".repeat(101)))
                .isInstanceOf(DataIntegrityViolationException.class);

        var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(processingPayment.getProviderRef()).isNull();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(readAvailableStock(productId)).isEqualTo(3L);
    }

    @Test
    void shouldRejectStaleFailureAfterCancellationCommitsWithoutRestoringStockTwice() throws Exception {
        UUID productId = persistProduct("SKU-CANCEL-BEFORE-FAILURE", 5L);
        UUID orderId = persistOrder("SKU-CANCEL-BEFORE-FAILURE", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        var paymentSnapshotRead = new CountDownLatch(1);
        var cancellationCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var failureFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
                var processingOrder = orderRepository.findById(orderId).orElseThrow();
                assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                assertThat(processingOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                paymentSnapshotRead.countDown();
                awaitPaymentSignal(cancellationCommitted, "Committed transition must precede the stale update");

                paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");
                entityManager.flush();
            }));
            awaitPaymentSignal(paymentSnapshotRead, "Payment and order must be read before the competing transition");

            paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
            cancellationCommitted.countDown();
            Throwable failureFailure = catchThrowable(() -> failureFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(failureFailure);
            var persistedPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(persistedPayment.getFailureCode()).isNull();
            assertThat(persistedPayment.getFailureMessage()).isNull();
            assertThat(persistedPayment.getProviderRef()).isNull();
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            cancellationCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectStaleFailureAfterSuccessCommitsAndKeepReservedStock() throws Exception {
        UUID productId = persistProduct("SKU-SUCCESS-BEFORE-FAILURE", 5L);
        UUID orderId = persistOrder("SKU-SUCCESS-BEFORE-FAILURE", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        var paymentSnapshotRead = new CountDownLatch(1);
        var successCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var failureFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
                var processingOrder = orderRepository.findById(orderId).orElseThrow();
                assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                assertThat(processingOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                paymentSnapshotRead.countDown();
                awaitPaymentSignal(successCommitted, "Committed transition must precede the stale update");

                paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");
                entityManager.flush();
            }));
            awaitPaymentSignal(paymentSnapshotRead, "Payment and order must be read before the competing transition");

            paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "committed-success-ref");
            successCommitted.countDown();
            Throwable failureFailure = catchThrowable(() -> failureFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(failureFailure);
            var persistedPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(persistedPayment.getFailureCode()).isNull();
            assertThat(persistedPayment.getFailureMessage()).isNull();
            assertThat(persistedPayment.getProviderRef()).isEqualTo("committed-success-ref");
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(readAvailableStock(productId)).isEqualTo(3L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            successCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectStaleSuccessAfterFailureCommitsAndKeepRestoredStock() throws Exception {
        UUID productId = persistProduct("SKU-FAILURE-BEFORE-SUCCESS", 5L);
        UUID orderId = persistOrder("SKU-FAILURE-BEFORE-SUCCESS", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        var paymentSnapshotRead = new CountDownLatch(1);
        var failureCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var successFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
                var processingOrder = orderRepository.findById(orderId).orElseThrow();
                assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                assertThat(processingOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                paymentSnapshotRead.countDown();
                awaitPaymentSignal(failureCommitted, "Committed transition must precede the stale update");

                paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, "stale-success-ref");
                entityManager.flush();
            }));
            awaitPaymentSignal(paymentSnapshotRead, "Payment and order must be read before the competing transition");

            paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");
            failureCommitted.countDown();
            Throwable successFailure = catchThrowable(() -> successFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(successFailure);
            var persistedPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(persistedPayment.getFailureCode()).isEqualTo(402);
            assertThat(persistedPayment.getFailureMessage()).isEqualTo("Declined");
            assertThat(persistedPayment.getProviderRef()).isNull();
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            failureCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectStaleCancellationAfterFailureCommitsWithoutRestoringStockTwice() throws Exception {
        UUID productId = persistProduct("SKU-FAILURE-BEFORE-CANCEL", 5L);
        UUID orderId = persistOrder("SKU-FAILURE-BEFORE-CANCEL", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        var paymentSnapshotRead = new CountDownLatch(1);
        var failureCommitted = new CountDownLatch(1);
        var paymentExecutor = Executors.newSingleThreadExecutor();

        try {
            var cancellationFuture = paymentExecutor.submit(() -> transactionTemplate.executeWithoutResult(status -> {
                var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
                var processingOrder = orderRepository.findById(orderId).orElseThrow();
                assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
                assertThat(processingOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
                paymentSnapshotRead.countDown();
                awaitPaymentSignal(failureCommitted, "Committed transition must precede the stale update");

                paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
                entityManager.flush();
            }));
            awaitPaymentSignal(paymentSnapshotRead, "Payment and order must be read before the competing transition");

            paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");
            failureCommitted.countDown();
            Throwable cancellationFailure = catchThrowable(() -> cancellationFuture.get(20, TimeUnit.SECONDS));

            assertPaymentOptimisticLockFailure(cancellationFailure);
            var persistedPayment = paymentRepository.findById(paymentId).orElseThrow();
            assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(persistedPayment.getFailureCode()).isEqualTo(402);
            assertThat(persistedPayment.getFailureMessage()).isEqualTo("Declined");
            assertThat(persistedPayment.getProviderRef()).isNull();
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        } finally {
            failureCommitted.countDown();
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRollBackFailureAndStockRestorationWhenCallerFails() {
        UUID productId = persistProduct("SKU-FAILURE-ROLLBACK", 5L);
        UUID orderId = persistOrder("SKU-FAILURE-ROLLBACK", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);

        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");
            entityManager.flush();
            entityManager.clear();
            assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                    .isEqualTo(OrderStatus.PENDING_PAYMENT);
            assertThat(readAvailableStock(productId)).isEqualTo(5L);
            throw new IllegalStateException("Caller failed.");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Caller failed.");

        var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(processingPayment.getFailureCode()).isNull();
        assertThat(processingPayment.getFailureMessage()).isNull();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(readAvailableStock(productId)).isEqualTo(3L);
    }

    @Test
    void shouldRollBackFailureAndOrderStateWhenReservedProductNoLongerExists() {
        UUID productId = persistProduct("SKU-MISSING-ON-FAILURE", 5L);
        UUID orderId = persistOrder("SKU-MISSING-ON-FAILURE", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);
        productRepository.deleteById(productId);

        assertThatThrownBy(() -> paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined"))
                .isInstanceOf(ProductNotFoundException.class);

        var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(processingPayment.getFailureCode()).isNull();
        assertThat(processingPayment.getFailureMessage()).isNull();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(productRepository.findById(productId)).isEmpty();
    }

    @Test
    void shouldKeepProcessingPaymentAndReservedStockWhenFailureMessageCannotBePersisted() {
        UUID productId = persistProduct("SKU-INVALID-FAILURE-MESSAGE", 5L);
        UUID orderId = persistOrder("SKU-INVALID-FAILURE-MESSAGE", 2L);
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest());
        UUID paymentId = createdPaymentResponse.id();
        paymentAttemptTransitionService.startProcessing(orderId, paymentId);

        assertThatThrownBy(() -> paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "M".repeat(501)))
                .isInstanceOf(DataIntegrityViolationException.class);

        var processingPayment = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(processingPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(processingPayment.getFailureCode()).isNull();
        assertThat(processingPayment.getFailureMessage()).isNull();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(readAvailableStock(productId)).isEqualTo(3L);
    }

    private void assertPaymentOptimisticLockFailure(Throwable paymentFailure) {
        assertThat(paymentFailure).isInstanceOf(ExecutionException.class);
        assertThat(paymentFailure.getCause())
                .isInstanceOfAny(OptimisticLockException.class, OptimisticLockingFailureException.class);
    }

    private void awaitPaymentSignal(CountDownLatch paymentSignal, String description) {
        try {
            assertThat(paymentSignal.await(10, TimeUnit.SECONDS)).as(description).isTrue();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Concurrent payment operation interrupted", interruptedException);
        }
    }

    private boolean tryCreatingPayment(UUID productId, UUID orderId, CyclicBarrier productReadBarrier) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                var initialProduct = productRepository.findById(productId).orElseThrow();
                assertThat(initialProduct.getQuantity()).isGreaterThanOrEqualTo(2L);

                // Ninguno continúa hasta que ambos hayan leído las existencias iniciales.
                awaitProductReadBarrier(productReadBarrier);

                paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest());
            });
            return true;
        } catch (InsufficientStockException reservationException) {
            return false;
        }
    }

    private void awaitProductReadBarrier(CyclicBarrier productReadBarrier) {
        try {
            productReadBarrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Concurrent checkout interrupted", interruptedException);
        } catch (Exception synchronizationException) {
            throw new IllegalStateException("Could not synchronize product reads", synchronizationException);
        }
    }

    private UUID persistReservedPayment(UUID orderId) {
        return transactionTemplate.execute(status -> {
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            persistedOrder.paymentInProgress();
            orderRepository.saveAndFlush(persistedOrder);
            return paymentRepository.saveAndFlush(PaymentAttemptEntity.builder()
                    .orderId(orderId).amount(new BigDecimal("200.00"))
                    .status(PaymentStatus.PROCESSING).provider(PaymentProvider.STRIPE).build()).getId();
        });
    }

    private UUID persistProduct(String sku, long stock) {
        UUID id = productRepository.saveAndFlush(ProductEntity.builder().sku(sku).name("Product")
                .price(new BigDecimal("100.00")).quantity(stock).build()).getId();
        productIds.add(id);
        return id;
    }

    private UUID persistOrder(String sku, long quantity) {
        UUID customerId = customerRepository
                .saveAndFlush(new CustomerEntity(UUID.randomUUID() + "@example.com", "Customer")).getId();
        customerIds.add(customerId);
        UUID id = orderRepository.saveAndFlush(OrderEntity.builder().customerId(customerId)
                .addItem(createOrderItem(sku, quantity)).build()).getId();
        orderIds.add(id);
        return id;
    }

    private OrderItemEntity createOrderItem(String sku, long quantity) {
        return OrderItemEntity.builder().sku(sku).unitPrice(new BigDecimal("100.00")).quantity(quantity).build();
    }

    private CreatePaymentAttemptRequest createPaymentRequest() {
        return new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
    }

    private long readAvailableStock(UUID id) {
        return productRepository.findById(id).orElseThrow().getQuantity();
    }
}
