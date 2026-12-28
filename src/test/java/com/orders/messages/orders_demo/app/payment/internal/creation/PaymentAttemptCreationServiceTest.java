package com.orders.messages.orders_demo.app.payment.internal.creation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.order.api.OrderData;
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InsufficientStockException;

import jakarta.persistence.OptimisticLockException;

@ExtendWith(MockitoExtension.class)
class PaymentAttemptCreationServiceTest {
    private static final String DEFAULT_IDEMPOTENCY_KEY = "idempotency_key";
    private static final BigDecimal DEFAULT_AMOUNT_TOTAL = BigDecimal.valueOf(100.00);

    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private OrderInternalApi orderInternalApi;
    @Mock
    private CustomerInternalApi customerInternalApi;
    @Mock
    private ProductInternalApi productInternalApi;
    @Mock
    private TransactionTemplate transactionTemplate;
    @InjectMocks
    private PaymentAttemptCreationService paymentAttemptCreationService;

    private UUID orderId;
    private UUID customerId;
    private ArgumentCaptor<PaymentAttemptEntity> paymentCaptor;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        paymentCaptor = ArgumentCaptor.forClass(PaymentAttemptEntity.class);
        lenient().when(transactionTemplate.execute(any())).thenAnswer(this::executePaymentTransaction);
    }

    @ParameterizedTest
    @EnumSource(Currency.class)
    void createPaymentAttempt_WhenOrderExistsAndIdempotencyIsUnique_ShouldSaveOrderAmountAndCurrency(
            Currency currency) {
        mockCustomer(CustomerStatus.ACTIVE);
        CreatePaymentAttemptRequest paymentRequest = new CreatePaymentAttemptRequest(
                PaymentProvider.NONE, DEFAULT_IDEMPOTENCY_KEY);
        when(orderInternalApi.getOrderDataForPayment(orderId))
                .thenReturn(new OrderData(orderId, customerId, currency, DEFAULT_AMOUNT_TOTAL));
        var orderItemResponse = createOrderItemResponse("SKU-RESERVE", 2L);
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId)).thenReturn(List.of(orderItemResponse));
        mockPaymentRepositorySave();

        PaymentAttemptResponse result = paymentAttemptCreationService.createPaymentAttempt(orderId, paymentRequest);

        verify(paymentAttemptRepository).save(paymentCaptor.capture());
        verify(orderInternalApi).markAsPaymentInProgress(orderId);
        verify(productInternalApi).decreaseProductStock("SKU-RESERVE", 2L);
        assertEquals(paymentCaptor.getValue().getId(), result.id());
        assertEquals(orderId, result.orderId());
        assertEquals(currency, paymentCaptor.getValue().getCurrency());
        assertEquals(DEFAULT_AMOUNT_TOTAL, paymentCaptor.getValue().getAmount());
        assertEquals(DEFAULT_IDEMPOTENCY_KEY, result.idempotencyKey());
        assertEquals(PaymentStatus.CREATED, result.status());
        assertEquals(PaymentProvider.NONE, result.provider());
    }

    @Test
    public void createPaymentAttempt_WhenOrderDoesNotExists_ShouldThrowOrderNotFoundException() {
        CreatePaymentAttemptRequest paymentRequest = new CreatePaymentAttemptRequest(
                PaymentProvider.NONE, DEFAULT_IDEMPOTENCY_KEY);
        when(orderInternalApi.getOrderDataForPayment(orderId)).thenThrow(new OrderNotFoundException());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, paymentRequest));

        assertEquals("Order could not be found.", result.getMessage());
        verify(paymentAttemptRepository).findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @Test
    public void createPaymentAttempt_WhenIdempotencyKeyExistsForSameOrder_ShouldReturnExistingPayment() {
        CreatePaymentAttemptRequest paymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.NONE,
                DEFAULT_IDEMPOTENCY_KEY);
        var expectedPayment = PaymentAttemptEntity.builder()
                .id(UUID.randomUUID()).orderId(orderId).currency(Currency.EUR)
                .amount(DEFAULT_AMOUNT_TOTAL).idempotencyKey(DEFAULT_IDEMPOTENCY_KEY)
                .status(PaymentStatus.PROCESSING).build();
        when(paymentAttemptRepository.findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(expectedPayment));

        PaymentAttemptResponse result = paymentAttemptCreationService.createPaymentAttempt(orderId, paymentRequest);

        assertEquals(expectedPayment.getId(), result.id());
        assertEquals(DEFAULT_AMOUNT_TOTAL, result.amount());
        assertEquals(Currency.EUR, expectedPayment.getCurrency());
        verify(paymentAttemptRepository).findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    public void createPaymentAttempt_WhenIdempotencyKeyExistsForAnotherOrder_ShouldRejectWithoutSaving() {
        UUID otherOrderId = UUID.randomUUID();
        CreatePaymentAttemptRequest createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.NONE,
                DEFAULT_IDEMPOTENCY_KEY);
        PaymentAttemptEntity existingPayment = createPaymentAttemptWithStatusAndOrder(otherOrderId,
                PaymentStatus.CREATED);
        when(paymentAttemptRepository.findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(existingPayment));

        InvalidPaymentStateException result = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertEquals("Requested order ID " + orderId + " is not equal to payment's order " + otherOrderId + ".",
                result.getMessage());
        assertEquals(otherOrderId, existingPayment.getOrderId());
        assertEquals(PaymentStatus.CREATED, existingPayment.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void createPaymentAttempt_WhenOrderCannotStartPayment_ShouldPropagateRejectionWithoutSaving() {
        mockCustomer(CustomerStatus.ACTIVE);
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);
        when(orderInternalApi.getOrderDataForPayment(orderId))
                .thenReturn(new OrderData(orderId, customerId, Currency.MXN, BigDecimal.ZERO));
        doThrow(new InvalidOrderStateException("Order must contain items and have a positive total to start payment."))
                .when(orderInternalApi).markAsPaymentInProgress(orderId);

        var result = assertThrows(InvalidOrderStateException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertEquals("Order must contain items and have a positive total to start payment.", result.getMessage());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @Test
    void createPaymentAttempt_WhenCustomerIsBlocked_ShouldRejectWithoutSavingOrLockingOrder() {
        mockCustomer(CustomerStatus.BLOCKED);
        when(orderInternalApi.getOrderDataForPayment(orderId))
                .thenReturn(new OrderData(orderId, customerId, Currency.MXN, DEFAULT_AMOUNT_TOTAL));
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);

        var result = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertEquals("Blocked customers cannot start payments.", result.getMessage());
        verify(orderInternalApi, never()).markAsPaymentInProgress(any(UUID.class));
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @Test
    void createPaymentAttempt_WhenExistingKeyBelongsToSameOrder_ShouldNotRevalidateCustomer() {
        var payment = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        when(paymentAttemptRepository.findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY)).thenReturn(Optional.of(payment));

        var result = paymentAttemptCreationService.createPaymentAttempt(orderId,
                new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY));

        assertEquals(payment.getId(), result.id());
        verifyNoInteractions(customerInternalApi, orderInternalApi, productInternalApi);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @Test
    void createPaymentAttempt_WhenOrderHasMultipleProducts_ShouldReserveEveryItemBeforeSaving() {
        mockCustomer(CustomerStatus.ACTIVE);
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);
        when(orderInternalApi.getOrderDataForPayment(orderId))
                .thenReturn(new OrderData(orderId, customerId, Currency.MXN, DEFAULT_AMOUNT_TOTAL));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId)).thenReturn(List.of(
                createOrderItemResponse("SKU-FIRST", 2L), createOrderItemResponse("SKU-SECOND", 3L)));
        mockPaymentRepositorySave();

        var createdPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest);

        InOrder reservationSequence = inOrder(orderInternalApi, productInternalApi, paymentAttemptRepository);
        reservationSequence.verify(orderInternalApi).getAllOrderItemsFromOrder(orderId);
        reservationSequence.verify(productInternalApi).decreaseProductStock("SKU-FIRST", 2L);
        reservationSequence.verify(productInternalApi).decreaseProductStock("SKU-SECOND", 3L);
        reservationSequence.verify(orderInternalApi).markAsPaymentInProgress(orderId);
        reservationSequence.verify(paymentAttemptRepository).save(any(PaymentAttemptEntity.class));
        assertEquals(PaymentStatus.CREATED, createdPaymentResponse.status());
    }

    @Test
    void createPaymentAttempt_WhenReservationFails_ShouldPropagateFailureWithoutSaving() {
        mockCustomer(CustomerStatus.ACTIVE);
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);
        when(orderInternalApi.getOrderDataForPayment(orderId))
                .thenReturn(new OrderData(orderId, customerId, Currency.MXN, DEFAULT_AMOUNT_TOTAL));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId)).thenReturn(List.of(
                createOrderItemResponse("SKU-FIRST", 2L), createOrderItemResponse("SKU-SECOND", 3L)));
        doNothing().when(productInternalApi).decreaseProductStock("SKU-FIRST", 2L);
        doThrow(new InsufficientStockException()).when(productInternalApi).decreaseProductStock("SKU-SECOND", 3L);

        var reservationException = assertThrows(InsufficientStockException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertEquals("Insufficient stock.", reservationException.getMessage());
        verify(productInternalApi).decreaseProductStock("SKU-FIRST", 2L);
        verify(productInternalApi).decreaseProductStock("SKU-SECOND", 3L);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @Test
    void createPaymentAttempt_WhenCommitReportsDuplicateIdempotencyKey_ShouldRecoverCommittedPayment() {
        var duplicateKeyFailure = createConstraintFailure("uk_idempotency_key");

        assertExistingPaymentReturnedAfterTransactionFailure(duplicateKeyFailure);
    }

    @Test
    void createPaymentAttempt_WhenOrderVersionConflicts_ShouldRecoverCommittedPayment() {
        var staleOrderFailure = new ObjectOptimisticLockingFailureException(OrderEntity.class, orderId);

        assertExistingPaymentReturnedAfterTransactionFailure(staleOrderFailure);
    }

    @Test
    void createPaymentAttempt_WhenJpaReportsVersionConflict_ShouldRecoverCommittedPayment() {
        var staleOrderFailure = new OptimisticLockException("Stale order");

        assertExistingPaymentReturnedAfterTransactionFailure(staleOrderFailure);
    }

    @Test
    void createPaymentAttempt_WhenWinningRequestAlreadyChangedOrderState_ShouldRecoverCommittedPayment() {
        var changedOrderFailure = new InvalidOrderStateException("Only pending orders can be modified.");

        assertExistingPaymentReturnedAfterTransactionFailure(changedOrderFailure);
    }

    @Test
    void createPaymentAttempt_WhenWinningRequestAlreadyReservedStock_ShouldRecoverCommittedPayment() {
        assertExistingPaymentReturnedAfterTransactionFailure(new InsufficientStockException());
    }

    @ParameterizedTest
    @ValueSource(strings = { "uk_provider_provider_ref", "uk_product_sku" })
    void createPaymentAttempt_WhenAnotherConstraintFails_ShouldPropagateWithoutRecovery(String constraintName) {
        var unrelatedConstraintFailure = createConstraintFailure(constraintName);
        doThrow(unrelatedConstraintFailure).when(transactionTemplate).execute(any());
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);

        var actualFailure = assertThrows(DataIntegrityViolationException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertSame(unrelatedConstraintFailure, actualFailure);
        verify(transactionTemplate).execute(any());
        verifyNoInteractions(paymentAttemptRepository, orderInternalApi, customerInternalApi, productInternalApi);
    }

    @Test
    void createPaymentAttempt_WhenOnlyErrorTextMentionsIdempotencyConstraint_ShouldNotRecover() {
        var unrelatedDatabaseFailure = new DataIntegrityViolationException("SQL mentions uk_idempotency_key");
        doThrow(unrelatedDatabaseFailure).when(transactionTemplate).execute(any());
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);

        var actualFailure = assertThrows(DataIntegrityViolationException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertSame(unrelatedDatabaseFailure, actualFailure);
        verify(transactionTemplate).execute(any());
        verifyNoInteractions(paymentAttemptRepository, orderInternalApi, customerInternalApi, productInternalApi);
    }

    @Test
    void createPaymentAttempt_WhenRecoveredKeyBelongsToAnotherOrder_ShouldRejectWithoutCreatingPayment() {
        var duplicateKeyFailure = createConstraintFailure("uk_idempotency_key");
        doThrow(duplicateKeyFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        var otherOrderPayment = createPaymentAttemptWithStatusAndOrder(UUID.randomUUID(), PaymentStatus.CREATED);
        when(paymentAttemptRepository.findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(otherOrderPayment));
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertEquals("Requested order ID " + orderId + " is not equal to payment's order " + otherOrderPayment.getOrderId() + ".",
                invalidPaymentStateException.getMessage());
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository).findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY);
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, customerInternalApi, productInternalApi);
    }

    @Test
    void createPaymentAttempt_WhenNoCommittedPaymentExistsAfterConflict_ShouldRethrowOriginalFailure() {
        var staleOrderFailure = new ObjectOptimisticLockingFailureException(OrderEntity.class, orderId);
        doThrow(staleOrderFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY)).thenReturn(Optional.empty());
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);

        var actualFailure = assertThrows(ObjectOptimisticLockingFailureException.class,
                () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

        assertSame(staleOrderFailure, actualFailure);
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository).findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY);
        verifyNoInteractions(orderInternalApi, customerInternalApi, productInternalApi);
    }

    @Test
    void createPaymentAttempt_WhenCallerOwnsFailedTransaction_ShouldPropagateWithoutRecovery() {
        var duplicateKeyFailure = createConstraintFailure("uk_idempotency_key");
        doThrow(duplicateKeyFailure).when(transactionTemplate).execute(any());
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            var actualFailure = assertThrows(DataIntegrityViolationException.class,
                    () -> paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest));

            assertSame(duplicateKeyFailure, actualFailure);
            verify(transactionTemplate).execute(any());
            verifyNoInteractions(paymentAttemptRepository, orderInternalApi, customerInternalApi, productInternalApi);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    private DataIntegrityViolationException createConstraintFailure(String constraintName) {
        var constraintViolation = new ConstraintViolationException("Duplicate key",
                new SQLException("Duplicate", "23505"),
                constraintName);
        return new DataIntegrityViolationException("Constraint violation", constraintViolation);
    }

    private void assertExistingPaymentReturnedAfterTransactionFailure(RuntimeException creationFailure) {
        doThrow(creationFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        var committedPayment = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        when(paymentAttemptRepository.findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(committedPayment));
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);

        var recoveredPaymentResponse = paymentAttemptCreationService.createPaymentAttempt(orderId,
                createPaymentRequest);

        assertEquals(committedPayment.getId(), recoveredPaymentResponse.id());
        assertEquals(orderId, recoveredPaymentResponse.orderId());
        assertEquals(DEFAULT_IDEMPOTENCY_KEY, recoveredPaymentResponse.idempotencyKey());
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository).findByIdempotencyKey(DEFAULT_IDEMPOTENCY_KEY);
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, customerInternalApi, productInternalApi);
    }

    private Object executePaymentTransaction(InvocationOnMock invocation) {
        TransactionCallback<?> transactionCallback = invocation.getArgument(0);
        return transactionCallback.doInTransaction(new SimpleTransactionStatus());
    }

    private void mockPaymentRepositorySave() {
        when(paymentAttemptRepository.save(any(PaymentAttemptEntity.class))).thenAnswer(i -> i.getArgument(0));
    }

    private void mockCustomer(CustomerStatus status) {
        when(customerInternalApi.getCustomer(customerId)).thenReturn(CustomerResponse.builder()
                .id(customerId).name("Test Customer").email("customer@example.com").status(status).build());
    }

    private OrderItemResponse createOrderItemResponse(String sku, long quantity) {
        return OrderItemResponse.builder().id(UUID.randomUUID()).orderId(orderId)
                .sku(sku).quantity(quantity).unitPrice(new BigDecimal("10.00"))
                .lineTotal(new BigDecimal("10.00").multiply(BigDecimal.valueOf(quantity))).build();
    }

    private static PaymentAttemptEntity createPaymentAttemptWithStatusAndOrder(UUID orderId,
            PaymentStatus status) {
        var paymentAttempt = PaymentAttemptEntity.builder()
                .id(UUID.randomUUID())
                .orderId(orderId)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY)
                .status(status)
                .build();
        return paymentAttempt;
    }
}
