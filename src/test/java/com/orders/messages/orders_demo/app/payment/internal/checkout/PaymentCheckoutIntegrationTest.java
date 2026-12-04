package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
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
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.product.internal.ProductEntity;
import com.orders.messages.orders_demo.app.product.internal.ProductRepository;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.StripeException;

import jakarta.persistence.EntityManager;

@Timeout(40)
@SpringBootTest(properties = {
        "payments.stripe.success-url=http://localhost:3000/checkout/success",
        "payments.stripe.cancel-url=http://localhost:3000/checkout/cancel"
})
class PaymentCheckoutIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    private static final String CHECKOUT_URL = "https://checkout.stripe.test/local";

    @Autowired
    private PaymentCheckoutService paymentCheckoutService;
    @Autowired
    private PaymentAttemptCreationService paymentCreationService;
    @Autowired
    private PaymentAttemptTransitionService paymentTransitionService;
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

    @MockitoSpyBean
    private PaymentCheckoutStateService checkoutStateService;

    @MockitoBean
    private StripeCheckoutService stripeCheckoutService;

    private UUID orderId;
    private UUID productId;
    private UUID customerId;
    private CreatePaymentAttemptRequest createPaymentRequest;
    private String checkoutId;

    @BeforeEach
    void setUp() {
        createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
        checkoutId = "cs_test_" + UUID.randomUUID();
    }

    @BeforeEach
    void setupDatabase() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {

            var customer = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Customer"));

            customerId = customer.getId();

            var product = productRepository.saveAndFlush(
                    ProductEntity.builder()
                            .sku("SKU-" + UUID.randomUUID())
                            .name("Checkout product")
                            .description("Product")
                            .price(new BigDecimal("123.50"))
                            .currency(Currency.USD)
                            .quantity(100L).build());
            productId = product.getId();

            var order = orderRepository.saveAndFlush(OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.USD)
                    .addItem(OrderItemEntity.builder()
                            .sku(product.getSku())
                            .description("Checkout item")
                            .unitPrice(new BigDecimal("123.50"))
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
    void shouldCommitProcessingBeforeProviderCallAndPersistCheckoutBeforeReturning() throws Exception {
        mockStripeCheckoutAndVerifyCommittedPaymentBeforeProviderCall();

        var checkoutResponse = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);

        var persistedPayment = paymentRepository.findById(checkoutResponse.paymentAttemptId()).orElseThrow();
        assertThat(persistedPayment.getProviderCheckoutId()).isEqualTo(checkoutId);
        assertThat(persistedPayment.getCheckoutUrl()).isEqualTo(CHECKOUT_URL);
        assertThat(persistedPayment.getProviderRef()).isNull();
        assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PAYMENT_IN_PROGRESS);
    }

    @Test
    void shouldReuseStoredCheckoutWithoutAnotherProviderRequestOrStockReservation() throws Exception {
        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse(checkoutId, CHECKOUT_URL));

        var firstCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);
        Long paymentVersion = paymentRepository.findById(firstCheckout.paymentAttemptId()).orElseThrow().getVersion();
        var repeatedCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);

        assertThat(repeatedCheckout).isEqualTo(firstCheckout);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(paymentRepository.findById(firstCheckout.paymentAttemptId()).orElseThrow().getVersion())
                .isEqualTo(paymentVersion);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);
        verify(stripeCheckoutService).createCheckoutSession(any());
    }

    @Test
    void shouldKeepUncertainAttemptAndRetrySameStoredDataAfterConnectionFailure() throws Exception {
        var connectionFailure = new ApiConnectionException("Connection timed out.");
        when(stripeCheckoutService.createCheckoutSession(any())).thenThrow(connectionFailure)
                .thenReturn(new StripeCheckoutResponse(checkoutId, CHECKOUT_URL));

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isSameAs(connectionFailure);
        var uncertainPayment = paymentRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey())
                .orElseThrow();
        assertThat(uncertainPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(uncertainPayment.getProviderCheckoutId()).isNull();
        assertThat(uncertainPayment.getCheckoutUrl()).isNull();
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);

        var recoveredCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);

        assertThat(recoveredCheckout.paymentAttemptId()).isEqualTo(uncertainPayment.getId());
        verify(stripeCheckoutService, times(2)).createCheckoutSession(
                new StripeCheckoutRequest(uncertainPayment.getId(), new BigDecimal("247.00"), Currency.USD,
                        "http://localhost:3000/checkout/success", "http://localhost:3000/checkout/cancel"));
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);
    }

    @Test
    void shouldRetrySameAttemptWhenProviderSucceededButAssociationCouldNotBeSaved() throws Exception {
        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse(checkoutId, CHECKOUT_URL));
        var storageFailure = new DataAccessResourceFailureException("Storage unavailable.");
        doThrow(storageFailure).doCallRealMethod().when(checkoutStateService).associateCheckout(any(), any(), any(),
                any(), any());

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isSameAs(storageFailure);
        var unassociatedPayment = paymentRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey())
                .orElseThrow();
        assertThat(unassociatedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        assertThat(unassociatedPayment.getProviderCheckoutId()).isNull();

        var recoveredCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);

        assertThat(recoveredCheckout.paymentAttemptId()).isEqualTo(unassociatedPayment.getId());
        assertThat(recoveredCheckout.providerCheckoutId()).isEqualTo(checkoutId);
        verify(stripeCheckoutService, times(2)).createCheckoutSession(
                new StripeCheckoutRequest(unassociatedPayment.getId(), new BigDecimal("247.00"), Currency.USD,
                        "http://localhost:3000/checkout/success", "http://localhost:3000/checkout/cancel"));
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);
    }

    @Test
    void shouldAssociateSameCheckoutOnlyOnceWhenRequestsRunConcurrently() throws Exception {
        var providerCallsReady = new CyclicBarrier(2);
        when(stripeCheckoutService.createCheckoutSession(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            providerCallsReady.await(10, TimeUnit.SECONDS);
            return new StripeCheckoutResponse(checkoutId, CHECKOUT_URL);
        });
        var checkoutExecutor = Executors.newFixedThreadPool(2);
        try {
            var firstCheckoutFuture = checkoutExecutor
                    .submit(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest));
            var secondCheckoutFuture = checkoutExecutor
                    .submit(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest));

            var firstCheckout = firstCheckoutFuture.get(20, TimeUnit.SECONDS);
            var secondCheckout = secondCheckoutFuture.get(20, TimeUnit.SECONDS);

            assertThat(secondCheckout).isEqualTo(firstCheckout);
            var persistedPayment = paymentRepository.findById(firstCheckout.paymentAttemptId()).orElseThrow();
            assertThat(persistedPayment.getVersion()).isEqualTo(2L);
            assertThat(persistedPayment.getProviderCheckoutId()).isEqualTo(checkoutId);
            assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);
        } finally {
            checkoutExecutor.shutdownNow();
            assertThat(checkoutExecutor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void shouldRejectAssociationIfPaymentWasCancelledDuringProviderCall() throws Exception {
        when(stripeCheckoutService.createCheckoutSession(any())).thenAnswer(invocation -> {
            StripeCheckoutRequest checkoutRequest = invocation.getArgument(0);
            paymentTransitionService.markAsCancelled(orderId, checkoutRequest.paymentAttemptId());
            return new StripeCheckoutResponse(checkoutId, CHECKOUT_URL);
        });

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isInstanceOf(InvalidPaymentStateException.class);

        var cancelledPayment = paymentRepository.findByIdempotencyKey(createPaymentRequest.idempotencyKey())
                .orElseThrow();
        assertThat(cancelledPayment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(cancelledPayment.getProviderCheckoutId()).isNull();
        assertThat(cancelledPayment.getCheckoutUrl()).isNull();
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(100L);
    }

    @Test
    void shouldRejectExistingKeyForDifferentProviderWithoutCallingStripe() {
        paymentCreationService.createPaymentAttempt(orderId,
                new CreatePaymentAttemptRequest(PaymentProvider.PAYPAL, createPaymentRequest.idempotencyKey()));

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment provider does not match the requested provider.");

        verifyNoInteractions(stripeCheckoutService);
        assertThat(paymentRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);
    }

    @Test
    void shouldRejectExpiredCreatedAttemptBeforeProviderCall() {
        var paymentResponse = paymentCreationService.createPaymentAttempt(orderId, createPaymentRequest);
        transactionTemplate.executeWithoutResult(transactionStatus -> entityManager.createNativeQuery(
                "UPDATE payment_attempt SET created_at = :createdAt WHERE id = :paymentId")
                .setParameter("createdAt", Instant.now().minusSeconds(1800))
                .setParameter("paymentId", paymentResponse.id()).executeUpdate());

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Expired payment attempts cannot start processing.");

        assertThat(paymentRepository.findById(paymentResponse.id()).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.CREATED);
        verifyNoInteractions(stripeCheckoutService);
    }

    @Test
    void shouldRejectReopeningPaidAttemptEvenWhenItHasStoredCheckout() throws Exception {
        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse(checkoutId, CHECKOUT_URL));
        var firstCheckout = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);
        paymentTransitionService.markAsSucceeded(orderId, firstCheckout.paymentAttemptId(),
                "payment-ref-" + UUID.randomUUID());

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isInstanceOf(InvalidPaymentStateException.class);

        verify(stripeCheckoutService).createCheckoutSession(any());
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);
    }

    @Test
    void shouldRejectCallerTransactionBeforeCreatingAttempt() {
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(transactionStatus -> {
            try {
                paymentCheckoutService.createCheckout(orderId, createPaymentRequest);
            } catch (StripeException unexpectedFailure) {
                throw new AssertionError(unexpectedFailure);
            }
        })).isInstanceOf(IllegalStateException.class);

        assertThat(paymentRepository.findByOrderId(orderId)).isEmpty();
        assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(100L);
        verifyNoInteractions(stripeCheckoutService);
    }

    private void mockStripeCheckoutAndVerifyCommittedPaymentBeforeProviderCall() throws Exception {
        when(stripeCheckoutService.createCheckoutSession(any())).thenAnswer(invocation -> {

            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();

            StripeCheckoutRequest checkoutRequest = invocation.getArgument(0);
            var committedPayment = paymentRepository.findById(checkoutRequest.paymentAttemptId()).orElseThrow();

            assertThat(committedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
            assertThat(committedPayment.getCurrency()).isEqualTo(Currency.USD);
            assertThat(committedPayment.getAmount()).isEqualByComparingTo("247.00");
            assertThat(committedPayment.getProviderCheckoutId()).isNull();
            assertThat(productRepository.findById(productId).orElseThrow().getQuantity()).isEqualTo(98L);

            return new StripeCheckoutResponse(checkoutId, CHECKOUT_URL);
        });
    }

}
