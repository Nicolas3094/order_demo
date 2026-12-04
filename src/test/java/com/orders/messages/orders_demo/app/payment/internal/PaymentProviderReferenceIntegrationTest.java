package com.orders.messages.orders_demo.app.payment.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;

@SpringBootTest
class PaymentProviderReferenceIntegrationTest extends PostgresContainer {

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

    @Test
    void shouldRejectReferenceFromAnotherPaymentOfSameProviderWithoutChangingPaymentsOrdersOrStock()
            throws Exception {
        UUID productId = persistProduct();
        UUID firstOrderId = persistOrder(productId);
        UUID secondOrderId = persistOrder(productId);
        UUID firstPaymentId = createProcessingPayment(firstOrderId, PaymentProvider.STRIPE);
        UUID secondPaymentId = createProcessingPayment(secondOrderId, PaymentProvider.STRIPE);
        String providerReference = "shared-provider-ref";
        paymentAttemptTransitionService.markAsSucceeded(firstOrderId, firstPaymentId, providerReference);
        var firstPaymentBeforeRejection = paymentRepository.findById(firstPaymentId).orElseThrow();
        var secondPaymentBeforeRejection = paymentRepository.findById(secondPaymentId).orElseThrow();
        Long firstOrderVersion = orderRepository.findById(firstOrderId).orElseThrow().getVersion();
        Long secondOrderVersion = orderRepository.findById(secondOrderId).orElseThrow().getVersion();

        Throwable referenceConflict = catchThrowable(() -> paymentAttemptTransitionService.markAsSucceeded(
                secondOrderId, secondPaymentId, providerReference));

        assertThat(referenceConflict).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("A successful payment has the same provider reference.");
        var firstPaymentAfterRejection = paymentRepository.findById(firstPaymentId).orElseThrow();
        assertThat(firstPaymentAfterRejection.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(firstPaymentAfterRejection.getProviderRef()).isEqualTo(providerReference);
        assertThat(firstPaymentAfterRejection.getVersion()).isEqualTo(firstPaymentBeforeRejection.getVersion());
        assertThat(firstPaymentAfterRejection.getUpdatedAt()).isEqualTo(firstPaymentBeforeRejection.getUpdatedAt());
        var secondPaymentAfterRejection = paymentRepository.findById(secondPaymentId).orElseThrow();
        assertThat(secondPaymentAfterRejection.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(secondPaymentAfterRejection.getProviderRef()).isNull();
        assertThat(secondPaymentAfterRejection.getVersion()).isEqualTo(secondPaymentBeforeRejection.getVersion());
        assertThat(secondPaymentAfterRejection.getUpdatedAt()).isEqualTo(secondPaymentBeforeRejection.getUpdatedAt());
        var firstOrder = orderRepository.findById(firstOrderId).orElseThrow();
        assertThat(firstOrder.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(firstOrder.getVersion()).isEqualTo(firstOrderVersion);
        var secondOrder = orderRepository.findById(secondOrderId).orElseThrow();
        assertThat(secondOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
        assertThat(secondOrder.getVersion()).isEqualTo(secondOrderVersion);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(6L);
        assertThat(paymentRepository.findByOrderId(firstOrderId)).hasSize(1);
        assertThat(paymentRepository.findByOrderId(secondOrderId)).hasSize(1);
    }

    @Test
    void shouldAllowSameReferenceForDifferentProvidersAndKeepBothOrdersPaid() throws Exception {
        UUID productId = persistProduct();
        UUID stripeOrderId = persistOrder(productId);
        UUID paypalOrderId = persistOrder(productId);
        UUID stripePaymentId = createProcessingPayment(stripeOrderId, PaymentProvider.STRIPE);
        UUID paypalPaymentId = createProcessingPayment(paypalOrderId, PaymentProvider.PAYPAL);
        String providerReference = "shared-provider-ref";

        paymentAttemptTransitionService.markAsSucceeded(stripeOrderId, stripePaymentId, providerReference);
        paymentAttemptTransitionService.markAsSucceeded(paypalOrderId, paypalPaymentId, providerReference);

        var succeededPayments = paymentRepository.findAllById(List.of(stripePaymentId, paypalPaymentId));
        assertThat(succeededPayments).hasSize(2);
        assertThat(succeededPayments).extracting(PaymentAttemptEntity::getProvider)
                .containsExactlyInAnyOrder(PaymentProvider.STRIPE, PaymentProvider.PAYPAL);
        assertThat(succeededPayments).extracting(PaymentAttemptEntity::getProviderRef).containsOnly(providerReference);
        assertThat(succeededPayments).extracting(PaymentAttemptEntity::getStatus).containsOnly(PaymentStatus.SUCCEEDED);
        assertThat(orderRepository.findAllById(List.of(stripeOrderId, paypalOrderId)))
                .extracting(OrderEntity::getStatus).containsOnly(OrderStatus.PAID);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(6L);
    }

    @Test
    void shouldAcceptRepeatedReferenceForSamePaymentWithoutChangingVersionsOrStock() throws Exception {
        UUID productId = persistProduct();
        UUID orderId = persistOrder(productId);
        UUID paymentId = createProcessingPayment(orderId, PaymentProvider.STRIPE);
        String providerReference = "same-payment-ref";
        paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, providerReference);
        var paymentBeforeRepetition = paymentRepository.findById(paymentId).orElseThrow();
        Long orderVersionBeforeRepetition = orderRepository.findById(orderId).orElseThrow().getVersion();

        var repeatedPaymentResponse = paymentAttemptTransitionService.markAsSucceeded(
                orderId, paymentId, providerReference);

        assertThat(repeatedPaymentResponse.id()).isEqualTo(paymentId);
        assertThat(repeatedPaymentResponse.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(repeatedPaymentResponse.providerRef()).isEqualTo(providerReference);
        var paymentAfterRepetition = paymentRepository.findById(paymentId).orElseThrow();
        assertThat(paymentAfterRepetition.getVersion()).isEqualTo(paymentBeforeRepetition.getVersion());
        assertThat(paymentAfterRepetition.getUpdatedAt()).isEqualTo(paymentBeforeRepetition.getUpdatedAt());
        var paidOrder = orderRepository.findById(orderId).orElseThrow();
        assertThat(paidOrder.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(paidOrder.getVersion()).isEqualTo(orderVersionBeforeRepetition);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(8L);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
    }

    @Test
    void shouldAllowOnlyOneConcurrentSuccessAfterBothReferenceChecksPassWithoutChangingRejectedPayment()
            throws Exception {
        UUID productId = persistProduct();
        UUID firstOrderId = persistOrder(productId);
        UUID secondOrderId = persistOrder(productId);
        UUID firstPaymentId = createProcessingPayment(firstOrderId, PaymentProvider.STRIPE);
        UUID secondPaymentId = createProcessingPayment(secondOrderId, PaymentProvider.STRIPE);
        String providerReference = "concurrent-provider-ref";
        var firstPaymentBeforeRequests = paymentRepository.findById(firstPaymentId).orElseThrow();
        var secondPaymentBeforeRequests = paymentRepository.findById(secondPaymentId).orElseThrow();
        var initialPaymentVersions = Map.of(firstPaymentId, firstPaymentBeforeRequests.getVersion(),
                secondPaymentId, secondPaymentBeforeRequests.getVersion());
        var initialPaymentTimestamps = Map.of(firstPaymentId, firstPaymentBeforeRequests.getUpdatedAt(),
                secondPaymentId, secondPaymentBeforeRequests.getUpdatedAt());
        var initialOrderVersions = Map.of(firstOrderId,
                orderRepository.findById(firstOrderId).orElseThrow().getVersion(),
                secondOrderId, orderRepository.findById(secondOrderId).orElseThrow().getVersion());
        var referenceCheckBarrier = new CyclicBarrier(2);
        var paymentExecutor = Executors.newFixedThreadPool(2);

        // El repositorio es un proxy: conservamos su delegación a la consulta original.
        var originalRepositoryAnswer = mockingDetails(paymentRepository).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            boolean referenceExists = (boolean) originalRepositoryAnswer.answer(invocation);
            assertThat(referenceExists).isFalse();
            awaitPaymentReadBarrier(referenceCheckBarrier);
            return referenceExists;
        }).when(paymentRepository).existsByProviderAndProviderRef(PaymentProvider.STRIPE, providerReference);

        try {
            var firstSuccessFuture = paymentExecutor.submit(() -> catchThrowable(
                    () -> paymentAttemptTransitionService.markAsSucceeded(
                            firstOrderId, firstPaymentId, providerReference)));
            var secondSuccessFuture = paymentExecutor.submit(() -> catchThrowable(
                    () -> paymentAttemptTransitionService.markAsSucceeded(
                            secondOrderId, secondPaymentId, providerReference)));
            Throwable firstPaymentFailure = firstSuccessFuture.get(20, TimeUnit.SECONDS);
            Throwable secondPaymentFailure = secondSuccessFuture.get(20, TimeUnit.SECONDS);

            assertThat(Stream.of(firstPaymentFailure, secondPaymentFailure)
                    .filter(Objects::nonNull).toList())
                    .singleElement()
                    .isInstanceOfAny(DataIntegrityViolationException.class, InvalidPaymentStateException.class);
            var persistedPayments = paymentRepository.findAllById(List.of(firstPaymentId, secondPaymentId));
            assertThat(persistedPayments).hasSize(2);
            assertThat(persistedPayments).extracting(PaymentAttemptEntity::getStatus)
                    .containsExactlyInAnyOrder(PaymentStatus.SUCCEEDED, PaymentStatus.PROCESSING);
            var succeededPayment = persistedPayments.stream()
                    .filter(payment -> payment.getStatus() == PaymentStatus.SUCCEEDED).findFirst().orElseThrow();
            var rejectedPayment = persistedPayments.stream()
                    .filter(payment -> payment.getStatus() == PaymentStatus.PROCESSING).findFirst().orElseThrow();
            assertThat(succeededPayment.getProviderRef()).isEqualTo(providerReference);
            assertThat(succeededPayment.getVersion())
                    .isEqualTo(initialPaymentVersions.get(succeededPayment.getId()) + 1);
            assertThat(rejectedPayment.getProviderRef()).isNull();
            assertThat(rejectedPayment.getVersion()).isEqualTo(initialPaymentVersions.get(rejectedPayment.getId()));
            assertThat(rejectedPayment.getUpdatedAt()).isEqualTo(initialPaymentTimestamps.get(rejectedPayment.getId()));
            var paidOrder = orderRepository.findById(succeededPayment.getOrderId()).orElseThrow();
            assertThat(paidOrder.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(paidOrder.getVersion()).isEqualTo(initialOrderVersions.get(paidOrder.getId()) + 1);
            var processingOrder = orderRepository.findById(rejectedPayment.getOrderId()).orElseThrow();
            assertThat(processingOrder.getStatus()).isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
            assertThat(processingOrder.getVersion()).isEqualTo(initialOrderVersions.get(processingOrder.getId()));
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(6L);
        } finally {
            paymentExecutor.shutdownNow();
            assertThat(paymentExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void awaitPaymentReadBarrier(CyclicBarrier paymentReadBarrier) {
        try {
            paymentReadBarrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Concurrent payment interrupted", interruptedException);
        } catch (BrokenBarrierException | TimeoutException synchronizationException) {
            throw new IllegalStateException("Could not synchronize payment reads", synchronizationException);
        }
    }

    private UUID createProcessingPayment(UUID orderId, PaymentProvider provider) {
        var createPaymentRequest = new CreatePaymentAttemptRequest(provider, UUID.randomUUID().toString());
        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest);
        paymentAttemptTransitionService.startProcessing(orderId, createdPaymentResponse.id());
        return createdPaymentResponse.id();
    }

    private UUID persistProduct() {
        var savedProduct = productRepository.saveAndFlush(ProductEntity.builder()
                .sku(UUID.randomUUID().toString()).name("Product").price(new BigDecimal("100.00"))
                .quantity(10L).build());
        productIds.add(savedProduct.getId());
        return savedProduct.getId();
    }

    private UUID persistOrder(UUID productId) {
        return transactionTemplate.execute(status -> {
            var savedCustomer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Customer"));
            customerIds.add(savedCustomer.getId());
            String productSku = productRepository.findById(productId).orElseThrow().getSku();
            var orderItem = OrderItemEntity.builder().sku(productSku)
                    .unitPrice(new BigDecimal("100.00")).quantity(2L).build();
            var savedOrder = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(savedCustomer.getId()).addItem(orderItem).build());
            orderIds.add(savedOrder.getId());
            return savedOrder.getId();
        });
    }
}
