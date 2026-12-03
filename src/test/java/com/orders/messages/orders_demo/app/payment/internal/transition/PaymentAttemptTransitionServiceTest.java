package com.orders.messages.orders_demo.app.payment.internal.transition;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;

import jakarta.persistence.OptimisticLockException;

@ExtendWith(MockitoExtension.class)
class PaymentAttemptTransitionServiceTest {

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
    @Mock
    private Clock clock;

    @InjectMocks
    private PaymentAttemptTransitionService paymentAttemptTransitionService;

    private static final Instant TEST_NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final String DEFAULT_IDEMPOTENCY_KEY = "idempotency_key";
    private static final String DEFAULT_PROVIDER_REF = "providerRef";

    private UUID orderId;
    private UUID customerId;
    private UUID paymentId;

    @BeforeEach
    public void setup() {
        orderId = UUID.randomUUID();
        customerId = UUID.randomUUID();
        lenient().when(transactionTemplate.execute(any())).thenAnswer(this::executePaymentTransaction);
        lenient().when(clock.instant()).thenReturn(TEST_NOW);
    }

    /*
     * START PROCESSING
     */

    @Test
    void startProcessing_WhenPaymentIsCreated_ShouldSaveProcessingPayment() {
        mockCustomer(CustomerStatus.ACTIVE);
        when(orderInternalApi.getOrderById(orderId)).thenReturn(OrderResponse.builder()
                .setId(orderId).customerId(customerId).build());
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));
        mockPaymentRepositorySave();

        var processingPaymentResponse = paymentAttemptTransitionService.startProcessing(orderId, paymentId);

        verify(orderInternalApi).validateCanReceivePayment(orderId);
        verify(paymentAttemptRepository).save(createdPaymentAttempt);
        verifyNoInteractions(productInternalApi);
        assertEquals(paymentId, processingPaymentResponse.id());
        assertEquals(PaymentStatus.PROCESSING, processingPaymentResponse.status());
        assertEquals(DEFAULT_IDEMPOTENCY_KEY, processingPaymentResponse.idempotencyKey());
    }

    @Test
    void startProcessing_WhenPaymentIsNotFound_ShouldRejectWithoutUpdating() {
        paymentId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.startProcessing(orderId, paymentId));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, customerInternalApi, productInternalApi);
    }

    @Test
    void startProcessing_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutUpdating() {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        UUID otherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.startProcessing(otherOrderId, paymentId));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, customerInternalApi, productInternalApi);
    }

    @Test
    void startProcessing_WhenOrderCannotReceivePayment_ShouldRejectBeforeUpdating() {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));
        doThrow(new InvalidOrderStateException("This order cannot receive payment attempts."))
                .when(orderInternalApi).validateCanReceivePayment(orderId);

        var invalidOrderStateException = assertThrows(InvalidOrderStateException.class,
                () -> paymentAttemptTransitionService.startProcessing(orderId, paymentId));

        assertEquals("This order cannot receive payment attempts.", invalidOrderStateException.getMessage());
        verifyNoInteractions(customerInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = "CREATED")
    void startProcessing_WhenStateIsNotCreated_ShouldRejectWithoutSaving(PaymentStatus initialStatus) {
        mockCustomer(CustomerStatus.ACTIVE);
        when(orderInternalApi.getOrderById(orderId)).thenReturn(OrderResponse.builder()
                .setId(orderId).customerId(customerId).build());
        var originalPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, initialStatus);
        paymentId = originalPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(originalPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.startProcessing(orderId, paymentId));

        assertEquals("Only created payments can start processing.", invalidPaymentStateException.getMessage());
        assertEquals(initialStatus, originalPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(productInternalApi);
    }

    @Test
    void startProcessing_WhenCustomerIsBlocked_ShouldRejectWithoutChangingPayment() {
        var payment = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        when(paymentAttemptRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(orderInternalApi.getOrderById(orderId)).thenReturn(OrderResponse.builder()
                .setId(orderId).customerId(customerId).build());
        mockCustomer(CustomerStatus.BLOCKED);

        var result = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.startProcessing(orderId, payment.getId()));

        assertEquals("Blocked customers cannot start payments.", result.getMessage());
        assertEquals(PaymentStatus.CREATED, payment.getStatus());
        verifyNoInteractions(productInternalApi);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verify(orderInternalApi, never()).getOrderDataForPayment(any(UUID.class));
    }

    @ParameterizedTest
    @ValueSource(longs = { 900, 901 })
    void startProcessing_WhenPaymentDeadlineHasBeenReached_ShouldRejectBeforeChangingAnything(
            long paymentAgeInSeconds) {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        ReflectionTestUtils.setField(createdPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(paymentAgeInSeconds));
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.startProcessing(orderId, paymentId));

        assertEquals("Expired payment attempts cannot start processing.", invalidPaymentStateException.getMessage());
        assertEquals(PaymentStatus.CREATED, createdPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi, customerInternalApi);
    }

    /*
     * MARK AS SUCCEEDED
     */

    @Test
    public void markAsSucceeded_WhenProcessingPaymentIsFoundAndOrderCanAcceptPayments_ShouldCompleteOrderAndPaymentAndGetProviderRef() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));
        mockPaymentRepositorySave();

        var succeededPaymentResponse = paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId,
                DEFAULT_PROVIDER_REF);

        InOrder successSequence = inOrder(orderInternalApi, paymentAttemptRepository);
        successSequence.verify(orderInternalApi).markAsPaid(orderId);
        successSequence.verify(paymentAttemptRepository).save(processingPaymentAttempt);
        verifyNoInteractions(productInternalApi);
        assertEquals(paymentId, succeededPaymentResponse.id());
        assertEquals(PaymentStatus.SUCCEEDED, succeededPaymentResponse.status());
        assertEquals(DEFAULT_PROVIDER_REF, succeededPaymentResponse.providerRef());
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void markAsSucceeded_WhenReferenceBelongsToAnotherPaymentOfSameProvider_ShouldRejectWithoutEffects(
            PaymentProvider paymentProvider) {
        var processingPaymentAttempt = PaymentAttemptEntity.builder()
                .id(UUID.randomUUID()).orderId(orderId).provider(paymentProvider)
                .status(PaymentStatus.PROCESSING).idempotencyKey(DEFAULT_IDEMPOTENCY_KEY).build();
        paymentId = processingPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));
        when(paymentAttemptRepository.existsByProviderAndProviderRef(paymentProvider, DEFAULT_PROVIDER_REF))
                .thenReturn(true);

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

        assertEquals("A successful payment has the same provider reference.",
                invalidPaymentStateException.getMessage());
        assertEquals(PaymentStatus.PROCESSING, processingPaymentAttempt.getStatus());
        assertNull(processingPaymentAttempt.getProviderRef());
        InOrder referenceValidationSequence = inOrder(paymentAttemptRepository);
        referenceValidationSequence.verify(paymentAttemptRepository).findById(paymentId);
        referenceValidationSequence.verify(paymentAttemptRepository)
                .existsByProviderAndProviderRef(paymentProvider, DEFAULT_PROVIDER_REF);
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenPaymentIsNotFound_ShouldRejectWithoutUpdating() {
        paymentId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutUpdating() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        UUID otherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(otherOrderId, paymentId, DEFAULT_PROVIDER_REF));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenOrderCannotBeMarkedPaid_ShouldPropagateWithoutSaving() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        var paymentAfterRollback = PaymentAttemptEntity.builder().id(paymentId).orderId(orderId)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY).status(PaymentStatus.PROCESSING).build();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt),
                Optional.of(paymentAfterRollback));
        doThrow(new InvalidOrderStateException("Only pending orders can be marked as paid."))
                .when(orderInternalApi).markAsPaid(orderId);

        var invalidOrderStateException = assertThrows(InvalidOrderStateException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

        assertEquals("Only pending orders can be marked as paid.", invalidOrderStateException.getMessage());
        verify(orderInternalApi).markAsPaid(orderId);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = { "PROCESSING", "SUCCEEDED" })
    void markAsSucceeded_WhenStateCannotSucceed_ShouldRejectWithoutEffects(PaymentStatus initialStatus) {
        var originalPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, initialStatus);
        paymentId = originalPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(originalPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

        assertEquals("Only processing payments can be marked as succeeded.", invalidPaymentStateException.getMessage());
        assertEquals(initialStatus, originalPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenSameNotificationIsRepeated_ShouldReturnWithoutUpdatingPaymentOrOrder() {
        var succeededPaymentAttempt = createSucceededPaymentAttempt("ref-repeat");
        when(paymentAttemptRepository.findById(succeededPaymentAttempt.getId()))
                .thenReturn(Optional.of(succeededPaymentAttempt));

        var repeatedSuccessResponse = paymentAttemptTransitionService.markAsSucceeded(
                orderId, succeededPaymentAttempt.getId(), "ref-repeat");

        assertEquals(succeededPaymentAttempt.getId(), repeatedSuccessResponse.id());
        assertEquals(PaymentStatus.SUCCEEDED, repeatedSuccessResponse.status());
        assertEquals("ref-repeat", repeatedSuccessResponse.providerRef());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verify(paymentAttemptRepository, never()).existsByProviderAndProviderRef(any(PaymentProvider.class),
                anyString());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenRepeatedReferenceDiffers_ShouldRejectWithoutEffects() {
        var succeededPaymentAttempt = createSucceededPaymentAttempt("original-reference");
        when(paymentAttemptRepository.findById(succeededPaymentAttempt.getId()))
                .thenReturn(Optional.of(succeededPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, succeededPaymentAttempt.getId(),
                        "another-reference"));

        assertEquals("Successful payment has a different provider reference.",
                invalidPaymentStateException.getMessage());
        assertEquals("original-reference", succeededPaymentAttempt.getProviderRef());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenCommitConflictsWithIdenticalSuccess_ShouldReturnCommittedPayment() {
        var committedPayment = createSucceededPaymentAttempt(DEFAULT_PROVIDER_REF);
        var stalePaymentFailure = new ObjectOptimisticLockingFailureException(PaymentAttemptEntity.class,
                committedPayment.getId());
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var recoveredSuccessResponse = paymentAttemptTransitionService.markAsSucceeded(orderId,
                committedPayment.getId(),
                DEFAULT_PROVIDER_REF);

        assertEquals(committedPayment.getId(), recoveredSuccessResponse.id());
        assertEquals(PaymentStatus.SUCCEEDED, recoveredSuccessResponse.status());
        assertEquals(DEFAULT_PROVIDER_REF, recoveredSuccessResponse.providerRef());
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository).findById(committedPayment.getId());
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenReferenceCheckObservesIdenticalCommittedSuccess_ShouldReturnCommittedPayment() {
        var committedPayment = createSucceededPaymentAttempt(DEFAULT_PROVIDER_REF);
        var concurrentReferenceFailure = new InvalidPaymentStateException(
                "A successful payment has the same provider reference.");
        doThrow(concurrentReferenceFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate)
                .execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var recoveredSuccessResponse = paymentAttemptTransitionService.markAsSucceeded(orderId,
                committedPayment.getId(),
                DEFAULT_PROVIDER_REF);

        assertEquals(committedPayment.getId(), recoveredSuccessResponse.id());
        assertEquals(DEFAULT_PROVIDER_REF, recoveredSuccessResponse.providerRef());
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenCommittedReferenceDiffers_ShouldPropagateOriginalConflict() {
        var committedPayment = createSucceededPaymentAttempt("another-reference");
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var actualFailure = assertThrows(OptimisticLockException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, committedPayment.getId(),
                        DEFAULT_PROVIDER_REF));

        assertSame(stalePaymentFailure, actualFailure);
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = "SUCCEEDED")
    void markAsSucceeded_WhenCommittedStateIsNotSucceeded_ShouldPropagateOriginalConflict(
            PaymentStatus committedStatus) {
        var committedPayment = createPaymentAttemptWithStatusAndOrder(orderId, committedStatus);
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var actualFailure = assertThrows(OptimisticLockException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, committedPayment.getId(),
                        DEFAULT_PROVIDER_REF));

        assertSame(stalePaymentFailure, actualFailure);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenPaymentIsMissingAfterConflict_ShouldPropagateOriginalConflict() {
        paymentId = UUID.randomUUID();
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        var actualFailure = assertThrows(OptimisticLockException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

        assertSame(stalePaymentFailure, actualFailure);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @ValueSource(strings = { "uk_provider_provider_ref", "uk_idempotency_key" })
    void markAsSucceeded_WhenCommitFailsForIntegrityConstraint_ShouldNotAttemptRecovery(String constraintName) {
        var integrityFailure = createConstraintFailure(constraintName);
        doThrow(integrityFailure).when(transactionTemplate).execute(any());
        paymentId = UUID.randomUUID();

        var actualFailure = assertThrows(DataIntegrityViolationException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

        assertSame(integrityFailure, actualFailure);
        verify(transactionTemplate).execute(any());
        verifyNoInteractions(paymentAttemptRepository, orderInternalApi, productInternalApi);
    }

    @Test
    void markAsSucceeded_WhenCallerOwnsFailedTransaction_ShouldNotRecoverInsideIt() {
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).when(transactionTemplate).execute(any());
        paymentId = UUID.randomUUID();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            var actualFailure = assertThrows(OptimisticLockException.class,
                    () -> paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, DEFAULT_PROVIDER_REF));

            assertSame(stalePaymentFailure, actualFailure);
            verify(transactionTemplate).execute(any());
            verifyNoInteractions(paymentAttemptRepository, orderInternalApi, productInternalApi);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void markAsSucceeded_WhenRecoveredPaymentBelongsToAnotherOrder_ShouldPropagateOriginalConflict() {
        var anotherOrderPayment = PaymentAttemptEntity.builder().id(UUID.randomUUID()).orderId(UUID.randomUUID())
                .status(PaymentStatus.SUCCEEDED).providerRef(DEFAULT_PROVIDER_REF).build();
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(anotherOrderPayment.getId()))
                .thenReturn(Optional.of(anotherOrderPayment));

        var actualFailure = assertThrows(OptimisticLockException.class,
                () -> paymentAttemptTransitionService.markAsSucceeded(orderId, anotherOrderPayment.getId(),
                        DEFAULT_PROVIDER_REF));

        assertSame(stalePaymentFailure, actualFailure);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    /*
     * MARK AS FAILED
     */

    @Test
    void markAsFailed_WhenProcessingPaymentIsFound_ShouldSaveFailureAndRestoreStock() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId))
                .thenReturn(List.of(createOrderItemResponse("SKU-RESTORE", 2L)));
        mockPaymentRepositorySave();

        var failedPaymentResponse = paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined");

        InOrder failureSequence = inOrder(orderInternalApi, productInternalApi, paymentAttemptRepository);
        failureSequence.verify(orderInternalApi).markAsPending(orderId);
        failureSequence.verify(productInternalApi).increaseProductStock("SKU-RESTORE", 2L);
        failureSequence.verify(paymentAttemptRepository).save(processingPaymentAttempt);
        assertEquals(paymentId, failedPaymentResponse.id());
        assertEquals(PaymentStatus.FAILED, failedPaymentResponse.status());
        assertEquals(402, failedPaymentResponse.failureCode());
        assertEquals("Declined", failedPaymentResponse.failureMessage());
    }

    @Test
    void markAsFailed_WhenPaymentIsNotFound_ShouldRejectWithoutUpdating() {
        paymentId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined"));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsFailed_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutUpdating() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        UUID otherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.markAsFailed(otherOrderId, paymentId, 402, "Declined"));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = { "PROCESSING", "FAILED" })
    void markAsFailed_WhenStateCannotFail_ShouldRejectWithoutEffects(PaymentStatus initialStatus) {
        var originalPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, initialStatus);
        paymentId = originalPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(originalPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined"));

        assertEquals("Only processing payments can fail.", invalidPaymentStateException.getMessage());
        assertEquals(initialStatus, originalPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsFailed_WhenSameNotificationIsRepeated_ShouldReturnWithoutUpdating() {
        var failedPaymentAttempt = PaymentAttemptEntity.builder().id(UUID.randomUUID()).orderId(orderId)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY).status(PaymentStatus.FAILED)
                .failureCode(402).failureMessage("Declined").build();
        when(paymentAttemptRepository.findById(failedPaymentAttempt.getId()))
                .thenReturn(Optional.of(failedPaymentAttempt));

        var repeatedFailureResponse = paymentAttemptTransitionService.markAsFailed(
                orderId, failedPaymentAttempt.getId(), 402, "Declined");

        assertEquals(failedPaymentAttempt.getId(), repeatedFailureResponse.id());
        assertEquals(PaymentStatus.FAILED, repeatedFailureResponse.status());
        assertEquals(402, repeatedFailureResponse.failureCode());
        assertEquals("Declined", repeatedFailureResponse.failureMessage());
        verify(paymentAttemptRepository).findById(failedPaymentAttempt.getId());
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsFailed_WhenOrderCannotReturnToPending_ShouldPropagateWithoutRestoringStock() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        var paymentAfterRollback = PaymentAttemptEntity.builder().id(paymentId).orderId(orderId)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY).status(PaymentStatus.PROCESSING).build();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt),
                Optional.of(paymentAfterRollback));
        doThrow(new InvalidOrderStateException("Order cannot return to pending."))
                .when(orderInternalApi).markAsPending(orderId);

        var invalidOrderStateException = assertThrows(InvalidOrderStateException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined"));

        assertEquals("Order cannot return to pending.", invalidOrderStateException.getMessage());
        verifyNoInteractions(productInternalApi);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @Test
    void markAsFailed_WhenStockRestorationFails_ShouldPropagateWithoutSavingPayment() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId))
                .thenReturn(List.of(createOrderItemResponse("SKU-RESTORE", 2L)));
        doThrow(new IllegalStateException("Stock restoration failed."))
                .when(productInternalApi).increaseProductStock("SKU-RESTORE", 2L);

        var stockRestorationException = assertThrows(IllegalStateException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402, "Declined"));

        assertEquals("Stock restoration failed.", stockRestorationException.getMessage());
        verify(orderInternalApi).markAsPending(orderId);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    @ParameterizedTest
    @CsvSource({ "500, Declined", "402, Another failure", "500, Another failure" })
    void markAsFailed_WhenRepeatedFailureDetailsDiffer_ShouldRejectWithoutEffects(
            int repeatedFailureCode, String repeatedFailureMessage) {
        var failedPaymentAttempt = PaymentAttemptEntity.builder()
                .id(UUID.randomUUID())
                .orderId(orderId)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY)
                .status(PaymentStatus.FAILED)
                .failureCode(402)
                .failureMessage("Declined")
                .build();
        when(paymentAttemptRepository.findById(failedPaymentAttempt.getId()))
                .thenReturn(Optional.of(failedPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, failedPaymentAttempt.getId(),
                        repeatedFailureCode,
                        repeatedFailureMessage));

        assertEquals("Failed payment has different failure details.", invalidPaymentStateException.getMessage());
        assertEquals(PaymentStatus.FAILED, failedPaymentAttempt.getStatus());
        assertEquals(402, failedPaymentAttempt.getFailureCode());
        assertEquals("Declined", failedPaymentAttempt.getFailureMessage());
        verify(paymentAttemptRepository, times(2)).findById(failedPaymentAttempt.getId());
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsFailed_WhenCommitConflictsWithIdenticalFailure_ShouldReturnCommittedPaymentWithoutRestoringStock() {
        var committedPayment = createFailedPaymentAttempt(402, "Declined");
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var recoveredFailureResponse = paymentAttemptTransitionService.markAsFailed(orderId, committedPayment.getId(),
                402,
                "Declined");

        assertEquals(committedPayment.getId(), recoveredFailureResponse.id());
        assertEquals(PaymentStatus.FAILED, recoveredFailureResponse.status());
        assertEquals(402, recoveredFailureResponse.failureCode());
        assertEquals("Declined", recoveredFailureResponse.failureMessage());
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository).findById(committedPayment.getId());
        verifyNoMoreInteractions(paymentAttemptRepository);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsFailed_WhenOrderAlreadyReturnedToPendingForIdenticalFailure_ShouldReturnCommittedPayment() {
        var committedPayment = createFailedPaymentAttempt(402, "Declined");
        var changedOrderFailure = new InvalidOrderStateException("Order is already pending.");
        doThrow(changedOrderFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var recoveredFailureResponse = paymentAttemptTransitionService.markAsFailed(orderId, committedPayment.getId(),
                402,
                "Declined");

        assertEquals(committedPayment.getId(), recoveredFailureResponse.id());
        assertEquals(PaymentStatus.FAILED, recoveredFailureResponse.status());
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @CsvSource({ "500, Declined", "402, Another failure", "500, Another failure" })
    void markAsFailed_WhenCommittedFailureDetailsDiffer_ShouldPropagateOriginalConflict(int notifiedCode,
            String notifiedMessage) {
        var committedPayment = createFailedPaymentAttempt(402, "Declined");
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var actualFailure = assertThrows(OptimisticLockException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, committedPayment.getId(), notifiedCode,
                        notifiedMessage));

        assertSame(stalePaymentFailure, actualFailure);
        verify(transactionTemplate, times(2)).execute(any());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = "FAILED")
    void markAsFailed_WhenCommittedStateIsNotFailed_ShouldPropagateOriginalConflict(PaymentStatus committedStatus) {
        var committedPayment = createPaymentAttemptWithStatusAndOrder(orderId, committedStatus);
        var stalePaymentFailure = new OptimisticLockException("Stale payment");
        doThrow(stalePaymentFailure).doAnswer(this::executePaymentTransaction).when(transactionTemplate).execute(any());
        when(paymentAttemptRepository.findById(committedPayment.getId())).thenReturn(Optional.of(committedPayment));

        var actualFailure = assertThrows(OptimisticLockException.class,
                () -> paymentAttemptTransitionService.markAsFailed(orderId, committedPayment.getId(), 402, "Declined"));

        assertSame(stalePaymentFailure, actualFailure);
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    /*
     * MARK AS CANCELLED
     */

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = { "CREATED", "PROCESSING" })
    void markAsCancelled_WhenPaymentCanBeCancelled_ShouldSaveCancellationAndRestoreStock(PaymentStatus initialStatus) {
        var originalPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, initialStatus);
        paymentId = originalPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(originalPaymentAttempt));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId))
                .thenReturn(List.of(createOrderItemResponse("SKU-RESTORE", 2L)));
        mockPaymentRepositorySave();

        var cancelledPaymentResponse = paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);

        InOrder cancellationSequence = inOrder(productInternalApi, orderInternalApi, paymentAttemptRepository);
        cancellationSequence.verify(productInternalApi).increaseProductStock("SKU-RESTORE", 2L);
        cancellationSequence.verify(orderInternalApi).markAsPending(orderId);
        cancellationSequence.verify(paymentAttemptRepository).save(originalPaymentAttempt);
        assertEquals(paymentId, cancelledPaymentResponse.id());
        assertEquals(PaymentStatus.CANCELLED, cancelledPaymentResponse.status());
    }

    @Test
    void markAsCancelled_WhenStatusIsCancelled_ShouldReturnPersistedPaymentWithNoModification() {
        var cancelledPayment = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CANCELLED);
        paymentId = cancelledPayment.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(cancelledPayment));

        var cancelledPaymentResponse = paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);

        assertThat(cancelledPaymentResponse.id()).isEqualTo(paymentId);
        assertThat(cancelledPaymentResponse.amount()).isEqualByComparingTo(cancelledPayment.getAmount());
        assertThat(cancelledPaymentResponse.status()).isEqualTo(cancelledPayment.getStatus());
        assertThat(cancelledPaymentResponse.idempotencyKey()).isEqualTo(cancelledPayment.getIdempotencyKey());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderInternalApi, never()).markAsPending(any());
        verify(paymentAttemptRepository, never()).save(any());
    }

    @Test
    void markAsCancelled_WhenPaymentIsNotFound_ShouldRejectWithoutRestoringStock() {
        paymentId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.markAsCancelled(orderId, paymentId));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsCancelled_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutRestoringStock() {
        var processingPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        paymentId = processingPaymentAttempt.getId();
        UUID otherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(processingPaymentAttempt));

        var paymentNotFoundException = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptTransitionService.markAsCancelled(otherOrderId, paymentId));

        assertEquals("Payment attempt not found.", paymentNotFoundException.getMessage());
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = { "CREATED", "PROCESSING", "CANCELLED" })
    void markAsCancelled_WhenStateCannotBeCancelled_ShouldRejectWithoutEffects(PaymentStatus initialStatus) {
        var originalPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, initialStatus);
        paymentId = originalPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(originalPaymentAttempt));

        var invalidPaymentStateException = assertThrows(InvalidPaymentStateException.class,
                () -> paymentAttemptTransitionService.markAsCancelled(orderId, paymentId));

        assertEquals("Only created or processing payments can be cancelled.",
                invalidPaymentStateException.getMessage());
        assertEquals(initialStatus, originalPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void markAsCancelled_WhenStockRestorationFails_ShouldPropagateWithoutReturningOrderToPending() {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId))
                .thenReturn(List.of(createOrderItemResponse("SKU-RESTORE", 2L)));
        doThrow(new IllegalStateException("Stock restoration failed."))
                .when(productInternalApi).increaseProductStock("SKU-RESTORE", 2L);

        var stockRestorationException = assertThrows(IllegalStateException.class,
                () -> paymentAttemptTransitionService.markAsCancelled(orderId, paymentId));

        assertEquals("Stock restoration failed.", stockRestorationException.getMessage());
        verify(orderInternalApi, never()).markAsPending(any(UUID.class));
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
    }

    private PaymentAttemptEntity createFailedPaymentAttempt(int failureCode, String failureMessage) {
        return PaymentAttemptEntity.builder().id(UUID.randomUUID()).orderId(orderId).status(PaymentStatus.FAILED)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY).failureCode(failureCode).failureMessage(failureMessage)
                .build();
    }

    private DataIntegrityViolationException createConstraintFailure(String constraintName) {
        var constraintViolation = new ConstraintViolationException("Duplicate key",
                new SQLException("Duplicate", "23505"),
                constraintName);
        return new DataIntegrityViolationException("Constraint violation", constraintViolation);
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
        ReflectionTestUtils.setField(paymentAttempt, "createdAt", TEST_NOW);
        return paymentAttempt;
    }

    private PaymentAttemptEntity createSucceededPaymentAttempt(String providerReference) {
        return PaymentAttemptEntity.builder().id(UUID.randomUUID()).orderId(orderId)
                .idempotencyKey(DEFAULT_IDEMPOTENCY_KEY).status(PaymentStatus.SUCCEEDED)
                .providerRef(providerReference).build();
    }
}
