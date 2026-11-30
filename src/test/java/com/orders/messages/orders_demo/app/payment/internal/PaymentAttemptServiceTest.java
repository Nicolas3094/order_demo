package com.orders.messages.orders_demo.app.payment.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;
import com.orders.messages.orders_demo.app.product.internal.exceptions.ProductNotFoundException;

@ExtendWith(MockitoExtension.class)
public class PaymentAttemptServiceTest {

    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private OrderInternalApi orderInternalApi;

    @Mock
    private ProductInternalApi productInternalApi;

    @Mock
    private PaymentAttemptCreationService paymentAttemptCreationService;

    @Mock
    private PaymentAttemptTransitionService paymentAttemptTransitionService;

    @InjectMocks
    private PaymentAttemptService paymentAttemptService;

    private static final Instant TEST_NOW = Instant.parse("2030-01-01T12:00:00Z");
    private static final String DEFAULT_IDEMPOTENCY_KEY = "idempotency_key";

    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    public void setup() {
        orderId = UUID.randomUUID();
    }

    @Test
    public void getAllPayments_WhenOrderExists_ReturnsPaymentAttempts() {
        PaymentAttemptEntity payment1 = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        PaymentAttemptEntity payment2 = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.PROCESSING);
        doNothing().when(orderInternalApi).validateOrderExists(orderId);
        when(paymentAttemptRepository.findByOrderId(orderId)).thenReturn(List.of(payment1, payment2));

        List<PaymentAttemptResponse> result = paymentAttemptService.getAllPayments(orderId);

        assertEquals(2, result.size());
        assertEquals(payment1.getId(), result.get(0).id());
        assertEquals(payment2.getId(), result.get(1).id());
        assertEquals(payment1.getStatus(), result.get(0).status());
        assertEquals(payment2.getStatus(), result.get(1).status());
        assertEquals(payment1.getIdempotencyKey(), result.get(0).idempotencyKey());
        assertEquals(payment2.getIdempotencyKey(), result.get(1).idempotencyKey());
        verify(orderInternalApi).validateOrderExists(orderId);
        verify(paymentAttemptRepository).findByOrderId(orderId);
    }

    @Test
    public void getAllPayments_WhenOrderDoesNotExist_ThrowsOrderNotFoundException() {
        doThrow(new OrderNotFoundException()).when(orderInternalApi).validateOrderExists(orderId);

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> paymentAttemptService.getAllPayments(orderId));

        assertEquals("Order could not be found.", result.getMessage());

        verify(orderInternalApi).validateOrderExists(orderId);
        verify(paymentAttemptRepository, never()).findByOrderId(orderId);
    }

    /*
     *
     * getPaymentAttempt
     *
     */

    @Test
    public void getPaymentAttempt_WhenPaymentExists_ReturnsPayment() {
        PaymentAttemptEntity payment = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = payment.getId();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(payment));

        PaymentAttemptResponse result = paymentAttemptService.getPaymentAttempt(orderId, paymentId);

        assertEquals(paymentId, result.id());
        verify(paymentAttemptRepository).findById(paymentId);
    }

    @Test
    public void getPaymentAttempt_WhenPaymentDoesNotExist_ThrowsPaymentNotFoundException() {
        PaymentNotFoundException result = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptService.getPaymentAttempt(orderId, paymentId));

        assertEquals("Payment attempt not found.", result.getMessage());
        verify(paymentAttemptRepository).findById(paymentId);
    }

    @Test
    public void getPaymentAttempt_WhenPaymentOrderIdNotEqualToOrderId_ThrowsPaymentNotFoundException() {
        PaymentAttemptEntity payment = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        UUID otherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(payment));

        PaymentNotFoundException result = assertThrows(PaymentNotFoundException.class,
                () -> paymentAttemptService.getPaymentAttempt(otherOrderId, paymentId));

        assertEquals("Payment attempt not found.", result.getMessage());
        verify(paymentAttemptRepository).findById(paymentId);
    }

    /*
     *
     * createPaymentAttempt
     *
     */

    @Test
    void createPaymentAttempt_ShouldDelegateCreationAndReturnSameResponse() {
        var createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, DEFAULT_IDEMPOTENCY_KEY);
        var expectedPaymentResponse = PaymentAttemptResponse.builder()
                .id(UUID.randomUUID()).orderId(orderId).status(PaymentStatus.CREATED).build();
        when(paymentAttemptCreationService.createPaymentAttempt(orderId, createPaymentRequest))
                .thenReturn(expectedPaymentResponse);

        var actualPaymentResponse = paymentAttemptService.createPaymentAttempt(orderId, createPaymentRequest);

        assertSame(expectedPaymentResponse, actualPaymentResponse);
        verify(paymentAttemptCreationService).createPaymentAttempt(orderId, createPaymentRequest);
        verifyNoInteractions(paymentAttemptRepository, orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @ValueSource(longs = { 900, 901, 1800 })
    void expirePaymentAttemptIfDue_WhenUnsentPaymentReachesDeadline_ShouldCancelRestoreStockAndReturnOrderToPending(
            long paymentAgeInSeconds) {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        ReflectionTestUtils.setField(createdPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(paymentAgeInSeconds));
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId))
                .thenReturn(List.of(createOrderItemResponse("SKU-EXPIRATION", 2L)));

        boolean expired = paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW);

        assertEquals(true, expired);
        assertEquals(PaymentStatus.CANCELLED, createdPaymentAttempt.getStatus());
        InOrder expirationSequence = inOrder(productInternalApi, orderInternalApi, paymentAttemptRepository);
        expirationSequence.verify(productInternalApi).increaseProductStock("SKU-EXPIRATION", 2L);
        expirationSequence.verify(orderInternalApi).markAsPending(orderId);
        expirationSequence.verify(paymentAttemptRepository).save(createdPaymentAttempt);

    }

    @ParameterizedTest
    @ValueSource(longs = { -60, 0, 899 })
    void expirePaymentAttemptIfDue_WhenDeadlineHasNotBeenReached_ShouldReturnFalseWithoutEffects(
            long paymentAgeInSeconds) {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        ReflectionTestUtils.setField(createdPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(paymentAgeInSeconds));
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));

        boolean expired = paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW);

        assertEquals(false, expired);
        assertEquals(PaymentStatus.CREATED, createdPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = Mode.EXCLUDE, names = "CREATED")
    void expirePaymentAttemptIfDue_WhenPaymentIsNotCreated_ShouldReturnFalseWithoutEffects(
            PaymentStatus initialStatus) {
        var originalPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, initialStatus);
        paymentId = originalPaymentAttempt.getId();
        ReflectionTestUtils.setField(originalPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(1800));
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(originalPaymentAttempt));

        boolean expired = paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW);

        assertEquals(false, expired);
        assertEquals(initialStatus, originalPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void expirePaymentAttemptIfDue_WhenPaymentHasProviderReference_ShouldKeepReservation() {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        ReflectionTestUtils.setField(createdPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(1800));
        ReflectionTestUtils.setField(createdPaymentAttempt, "providerRef", "known-provider-operation");
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));

        boolean expired = paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW);

        assertEquals(false, expired);
        assertEquals(PaymentStatus.CREATED, createdPaymentAttempt.getStatus());
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void expirePaymentAttemptIfDue_WhenPaymentIsMissing_ShouldReturnFalseWithoutEffects() {
        paymentId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        boolean expired = paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW);

        assertEquals(false, expired);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void expirePaymentAttemptIfDue_ShouldUseEvaluationTimeRatherThanCurrentClock() {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        ReflectionTestUtils.setField(createdPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(900));
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));

        boolean expired = paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW.minusSeconds(1));

        assertEquals(false, expired);
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
        verifyNoInteractions(orderInternalApi, productInternalApi);
    }

    @Test
    void expirePaymentAttemptIfDue_WhenStockCannotBeRestored_ShouldPropagateWithoutSavingOrChangingOrder() {
        var createdPaymentAttempt = createPaymentAttemptWithStatusAndOrder(orderId, PaymentStatus.CREATED);
        paymentId = createdPaymentAttempt.getId();
        ReflectionTestUtils.setField(createdPaymentAttempt, "createdAt", TEST_NOW.minusSeconds(900));
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(createdPaymentAttempt));
        when(orderInternalApi.getAllOrderItemsFromOrder(orderId))
                .thenReturn(List.of(createOrderItemResponse("SKU-EXPIRATION", 2L)));
        var missingProductFailure = new ProductNotFoundException();
        doThrow(missingProductFailure).when(productInternalApi).increaseProductStock("SKU-EXPIRATION", 2L);

        var actualFailure = assertThrows(ProductNotFoundException.class,
                () -> paymentAttemptService.expirePaymentAttemptIfDue(paymentId, TEST_NOW));

        assertSame(missingProductFailure, actualFailure);
        verify(orderInternalApi, never()).markAsPending(any(UUID.class));
        verify(paymentAttemptRepository, never()).save(any(PaymentAttemptEntity.class));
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

}
