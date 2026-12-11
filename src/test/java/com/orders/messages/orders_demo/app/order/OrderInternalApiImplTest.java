package com.orders.messages.orders_demo.app.order;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.order.api.OrderData;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;

@ExtendWith(MockitoExtension.class)
public class OrderInternalApiImplTest {

    private static final UUID ORDER_ID = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

    private static final String ORDER_NOT_FOUND_MESSAGE = "Order with id 123e4567-e89b-12d3-a456-426614174000 not found.";

    @Mock
    private OrderRepository orderRepository;

    @InjectMocks
    private OrderInternalApiImpl orderInternalApi;

    /*
     * 
     * getOrderById
     * 
     */

    @Test
    public void getOrderById_WhenOrderIsFound_ShouldReturnOrderResponse() {
        OrderEntity order = createOrder();
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        OrderResponse result = orderInternalApi.getOrderById(ORDER_ID);

        assertEquals(order.getId(), result.id());
        assertEquals(order.getAmountTotal(), result.amountTotal());
        verify(orderRepository).findById(ORDER_ID);
    }

    @Test
    public void getOrderById_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID))
                .thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.getOrderById(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
        verify(orderRepository).findById(ORDER_ID);
    }

    /*
     * 
     * markAsPaid
     * 
     */

    @Test
    public void markAsPaid_WhenOrderIsFound_ShouldMarkOrderAsPaidAndSave() {
        OrderEntity order = createOrder(OrderStatus.PAYMENT_IN_PROGRESS);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        orderInternalApi.markAsPaid(ORDER_ID);

        assertEquals(OrderStatus.PAID, order.getStatus());
        verify(orderRepository).findById(ORDER_ID);
        verify(orderRepository).save(order);
    }

    @Test
    public void markAsPaid_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());
        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.markAsPaid(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    /*
     * 
     * markAsPaymentInProgress
     * 
     */

    @Test
    public void markAsPaymentInProgress_WhenOrderIsFound_ShouldMarkOrderAsPaymentInProgressAndSave() {
        OrderEntity order = createOrder();
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        orderInternalApi.markAsPaymentInProgress(ORDER_ID);

        assertEquals(OrderStatus.PAYMENT_IN_PROGRESS, order.getStatus());
        verify(orderRepository).findById(ORDER_ID);
        verify(orderRepository).save(order);
    }

    @Test
    public void markAsPaymentInProgress_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.markAsPaymentInProgress(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    @Test
    public void markAsPending_WhenOrderIsInProgress_ShouldMarkOrderPendingAndSave() {
        OrderEntity order = createOrderWithStatus(ORDER_ID, OrderStatus.PAYMENT_IN_PROGRESS);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        orderInternalApi.markAsPending(ORDER_ID);

        assertEquals(OrderStatus.PENDING_PAYMENT, order.getStatus());
        verify(orderRepository).save(order);
    }

    @Test
    public void markAsPending_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.markAsPending(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    /*
     * 
     * validateCanReceivePayment
     * 
     */

    @Test
    public void validateCanReceivePayment_WhenOrderHasPaymentInProgress_ShouldNotThrowException() {
        OrderEntity order = createOrder(OrderStatus.PAYMENT_IN_PROGRESS);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        orderInternalApi.validateCanReceivePayment(ORDER_ID);

        verify(orderRepository).findById(ORDER_ID);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, mode = Mode.EXCLUDE, names = { "PAYMENT_IN_PROGRESS" })
    public void validateCanReceivePayment_WhenOrderCannotAcceptPayments_ShouldThrowInvalidOrderStateException(
            OrderStatus status) {
        OrderEntity order = createOrderWithStatus(ORDER_ID, status);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        InvalidOrderStateException result = assertThrows(
                InvalidOrderStateException.class,
                () -> orderInternalApi.validateCanReceivePayment(ORDER_ID));

        assertEquals("Only pending orders can be modified.", result.getMessage());
    }

    @Test
    public void validateCanReceivePayment_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.validateCanReceivePayment(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
    }

    /*
     * 
     * getOrderDataForPayment
     * 
     */

    @ParameterizedTest
    @EnumSource(Currency.class)
    void getOrderDataForPayment_WhenOrderCanReceivePayment_ShouldReturnOrderAmountAndCurrency(Currency currency) {
        var order = OrderEntity.builder().id(ORDER_ID).customerId(UUID.randomUUID()).currency(currency)
                .addItem(OrderItemEntity.builder().description("Payment item")
                        .unitPrice(new BigDecimal("125.50")).quantity(2L).build())
                .build();
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        OrderData result = orderInternalApi.getOrderDataForPayment(ORDER_ID);

        assertEquals(ORDER_ID, result.orderId());
        assertEquals(order.getCustomerId(), result.customerId());
        assertEquals(currency, result.currency());
        assertEquals(order.getAmountTotal(), result.amountTotal());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, mode = Mode.EXCLUDE, names = { "PENDING_PAYMENT" })
    public void getOrderDataForPayment_WhenOrderCannotReceivePayment_ShouldThrowInvalidOrderStateException(
            OrderStatus status) {
        OrderEntity order = createOrderWithStatus(ORDER_ID, status);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        InvalidOrderStateException result = assertThrows(InvalidOrderStateException.class,
                () -> orderInternalApi.getOrderDataForPayment(ORDER_ID));

        assertEquals("Only pending orders can be modified.", result.getMessage());
    }

    @Test
    public void getOrderDataForPayment_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.getOrderDataForPayment(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
    }

    /*
     * 
     * validateOrderExists
     * 
     */

    @Test
    public void validateOrderExists_WhenOrderExists_ShouldNotThrowException() {
        when(orderRepository.existsById(ORDER_ID)).thenReturn(true);

        orderInternalApi.validateOrderExists(ORDER_ID);

        verify(orderRepository).existsById(ORDER_ID);
    }

    @Test
    public void validateOrderExists_WhenOrderDoesNotExist_ShouldThrowOrderNotFoundException() {
        when(orderRepository.existsById(ORDER_ID)).thenReturn(false);

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.validateOrderExists(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
        verify(orderRepository).existsById(ORDER_ID);
    }

    private static OrderEntity createOrder(OrderStatus status) {
        return OrderEntity.builder()
                .id(ORDER_ID)
                .status(status)
                .customerId(UUID.randomUUID())
                .currency(Currency.MXN)
                .addItem(
                        OrderItemEntity.builder()
                                .sku("SKU")
                                .description("Item")
                                .unitPrice(new BigDecimal("250.00"))
                                .quantity(1L)
                                .build())
                .build();
    }

    @Test
    void markAsPaymentInProgress_WhenOrderIsEmpty_ShouldRejectWithoutSaving() {
        var order = createOrderWithStatus(ORDER_ID, OrderStatus.PENDING_PAYMENT);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        var result = assertThrows(InvalidOrderStateException.class,
                () -> orderInternalApi.markAsPaymentInProgress(ORDER_ID));

        assertEquals("Order must contain items and have a positive total to start payment.", result.getMessage());
        assertEquals(OrderStatus.PENDING_PAYMENT, order.getStatus());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "0.0", "0.00", "-1.00" })
    void markAsPaymentInProgress_WhenTotalIsNotPositive_ShouldRejectWithoutSaving(String total) {
        var order = createOrder();
        // Force an inconsistent total to exercise the defensive validation independently of item presence.
        ReflectionTestUtils.setField(order, "amountTotal", new BigDecimal(total));
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        var result = assertThrows(InvalidOrderStateException.class,
                () -> orderInternalApi.markAsPaymentInProgress(ORDER_ID));

        assertEquals("Order must contain items and have a positive total to start payment.", result.getMessage());
        assertEquals(OrderStatus.PENDING_PAYMENT, order.getStatus());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    @Test
    void getAllOrderItemsFromOrder_WhenOrderContainsItems_ShouldReturnMappedItemsWithoutSaving() {
        var persistedOrder = createOrder();
        var persistedOrderItem = persistedOrder.getItems().get(0);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(persistedOrder));

        var orderItemResponses = orderInternalApi.getAllOrderItemsFromOrder(ORDER_ID);

        assertEquals(1, orderItemResponses.size());
        var orderItemResponse = orderItemResponses.get(0);
        assertEquals(persistedOrderItem.getId(), orderItemResponse.id());
        assertEquals(ORDER_ID, orderItemResponse.orderId());
        assertEquals(persistedOrderItem.getSku(), orderItemResponse.sku());
        assertEquals(persistedOrderItem.getDescription(), orderItemResponse.description());
        assertEquals(persistedOrderItem.getQuantity(), orderItemResponse.quantity());
        assertEquals(persistedOrderItem.getUnitPrice(), orderItemResponse.unitPrice());
        assertEquals(persistedOrderItem.getLineTotal(), orderItemResponse.lineTotal());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    @Test
    void getAllOrderItemsFromOrder_WhenOrderIsEmpty_ShouldReturnEmptyList() {
        var emptyOrder = createOrderWithStatus(ORDER_ID, OrderStatus.PENDING_PAYMENT);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(emptyOrder));

        var orderItemResponses = orderInternalApi.getAllOrderItemsFromOrder(ORDER_ID);

        assertEquals(List.of(), orderItemResponses);
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    @Test
    void getAllOrderItemsFromOrder_WhenOrderIsMissing_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        var orderNotFoundException = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.getAllOrderItemsFromOrder(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, orderNotFoundException.getMessage());
        verify(orderRepository, never()).save(any(OrderEntity.class));
    }

    /*
     * 
     * refund
     * 
     */

    @Test
    public void markAsRefunded_WhenOrderIsFound_ShouldMarkOrderAsRefunded() {
        OrderEntity order = createOrder();
        order.paymentInProgress();
        order.markAsPaid();
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        orderInternalApi.markAsRefunded(ORDER_ID);

        assertEquals(OrderStatus.REFUNDED, order.getStatus());
        verify(orderRepository).findById(ORDER_ID);
        verify(orderRepository).save(order);
    }

    @Test
    public void markAsRefunded_WhenOrderIsNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.markAsRefunded(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, result.getMessage());
        verifyNoMoreInteractions(orderRepository);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = { "PAID" }, mode = EnumSource.Mode.EXCLUDE)
    public void markAsRefunded_WhenOrderIsNotPaid_ShouldRejectMarkAsRefund(OrderStatus orderStatus) {
        OrderEntity order = createOrderWithStatus(ORDER_ID, orderStatus);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        assertThrows(InvalidOrderStateException.class, () -> orderInternalApi.markAsRefunded(ORDER_ID));

        verifyNoMoreInteractions(orderRepository);
    }

    @Test
    void restorePaidAfterRefundFailure_WhenOrderIsRefunded_ShouldRestoreAndSaveOrder() {
        var order = createOrderWithStatus(ORDER_ID, OrderStatus.REFUNDED);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        orderInternalApi.restorePaidAfterRefundFailure(ORDER_ID);

        assertEquals(OrderStatus.PAID, order.getStatus());
        verify(orderRepository).save(order);
    }

    @Test
    void restorePaidAfterRefundFailure_WhenOrderIsMissing_ShouldRejectWithoutSaving() {
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.empty());

        var restoreFailure = assertThrows(OrderNotFoundException.class,
                () -> orderInternalApi.restorePaidAfterRefundFailure(ORDER_ID));

        assertEquals(ORDER_NOT_FOUND_MESSAGE, restoreFailure.getMessage());
        verify(orderRepository, never()).save(any());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = "REFUNDED", mode = EnumSource.Mode.EXCLUDE)
    void restorePaidAfterRefundFailure_WhenOrderIsNotRefunded_ShouldRejectWithoutSaving(OrderStatus orderStatus) {
        var order = createOrderWithStatus(ORDER_ID, orderStatus);
        when(orderRepository.findById(ORDER_ID)).thenReturn(Optional.of(order));

        assertThrows(InvalidOrderStateException.class, () -> orderInternalApi.restorePaidAfterRefundFailure(ORDER_ID));

        assertEquals(orderStatus, order.getStatus());
        verify(orderRepository, never()).save(any());
    }

    private static OrderEntity createOrder() {
        return OrderEntity.builder()
                .id(ORDER_ID)
                .customerId(UUID.randomUUID())
                .currency(Currency.MXN)
                .addItem(
                        OrderItemEntity.builder()
                                .sku("SKU")
                                .description("Item")
                                .unitPrice(new BigDecimal("250.00"))
                                .quantity(1L)
                                .build())
                .build();
    }

    private static OrderEntity createOrderWithStatus(UUID orderId, OrderStatus status) {
        return OrderEntity.builder()
                .id(orderId)
                .customerId(UUID.randomUUID())
                .currency(Currency.MXN)
                .status(status)
                .build();
    }
}