package com.orders.messages.orders_demo.app.order.internal.order_item;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.ValueSource;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;

public class OrderItemEntityTest {

    @Test
    public void onInitialize_ShouldGetCorrectLineTotal() {
        BigDecimal expectedResult = new BigDecimal("1230.00");
        OrderItemEntity orderItem = OrderItemEntity.builder()
                .sku("sku")
                .description("description")
                .unitPrice(new BigDecimal("123.00"))
                .quantity(10L)
                .build();

        assertEquals(expectedResult, orderItem.getLineTotal());
    }

    @Test
    public void changeQuantity_WhenOrderIsPending_ShouldUpdateLineTotal() {
        BigDecimal expectedResult = new BigDecimal("12300.00");
        OrderEntity order = createOrderWithStatus(OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItemWithOrderStatus();
        order.addItem(orderItem);

        orderItem.changeQuantity(100L);

        assertEquals(expectedResult, orderItem.getLineTotal());
        assertEquals(100L, orderItem.getQuantity());
    }

    @ParameterizedTest
    @ValueSource(longs = { 0L, -1L, Long.MIN_VALUE })
    void changeQuantity_WhenQuantityIsZeroOrNegative_ShouldRejectWithoutChangingItemOrTotals(long invalidQuantity) {
        var order = createOrderWithStatus(OrderStatus.PENDING_PAYMENT);
        var orderItem = createOrderItemWithOrderStatus();
        order.addItem(orderItem);
        Long originalQuantity = orderItem.getQuantity();
        BigDecimal originalUnitPrice = orderItem.getUnitPrice();
        BigDecimal originalLineTotal = orderItem.getLineTotal();
        BigDecimal originalOrderTotal = order.getAmountTotal();

        Throwable quantityFailure = catchThrowable(() -> orderItem.changeQuantity(invalidQuantity));

        assertThat(quantityFailure).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Quantity must be positive.");
        assertThat(orderItem.getQuantity()).isEqualTo(originalQuantity);
        assertThat(orderItem.getUnitPrice()).isEqualByComparingTo(originalUnitPrice);
        assertThat(orderItem.getLineTotal()).isEqualByComparingTo(originalLineTotal);
        assertThat(orderItem.getOrder()).isSameAs(order);
        assertThat(order.getItems()).containsExactly(orderItem);
        assertThat(order.getAmountTotal()).isEqualByComparingTo(originalOrderTotal);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void changeQuantity_WhenQuantityIsNull_ShouldRejectWithoutChangingItemOrTotals() {
        var order = createOrderWithStatus(OrderStatus.PENDING_PAYMENT);
        var orderItem = createOrderItemWithOrderStatus();
        order.addItem(orderItem);
        Long originalQuantity = orderItem.getQuantity();
        BigDecimal originalLineTotal = orderItem.getLineTotal();
        BigDecimal originalOrderTotal = order.getAmountTotal();

        Throwable quantityFailure = catchThrowable(() -> orderItem.changeQuantity(null));

        assertThat(quantityFailure).isInstanceOf(NullPointerException.class)
                .hasMessage("Quantity cannot be null.");
        assertThat(orderItem.getQuantity()).isEqualTo(originalQuantity);
        assertThat(orderItem.getLineTotal()).isEqualByComparingTo(originalLineTotal);
        assertThat(orderItem.getOrder()).isSameAs(order);
        assertThat(order.getItems()).containsExactly(orderItem);
        assertThat(order.getAmountTotal()).isEqualByComparingTo(originalOrderTotal);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, mode = Mode.EXCLUDE, names = { "PENDING_PAYMENT" })
    public void changeQuantity_WhenOrderIsNotPending_ShouldThrowInvalidOrderItemExcepion(OrderStatus orderStatus) {
        OrderEntity order = createOrderWithStatus(orderStatus);
        OrderItemEntity orderItem = createOrderItemWithOrderStatus();
        order.addItem(orderItem);

        InvalidOrderStateException result = assertThrows(InvalidOrderStateException.class,
                () -> orderItem.changeQuantity(10L));

        assertEquals("Only pending orders can be modified.", result.getMessage());
    }

    @Test
    public void changeQuantity_WhenOrderIsNotAttached_ShouldThrowIllegalStateException() {
        OrderItemEntity orderItem = createOrderItemWithOrderStatus();

        IllegalStateException result = assertThrows(IllegalStateException.class,
                () -> orderItem.changeQuantity(2L));

        assertEquals("OrderItem is not attached to an Order.", result.getMessage());
    }

    @Test
    public void builder_WhenSkuIsBlank_ShouldThrowIllegalArgumentException() {

        IllegalArgumentException result = assertThrows(IllegalArgumentException.class,
                () -> OrderItemEntity.builder()
                        .sku("")
                        .build());

        assertEquals("Sku cannot be blank.", result.getMessage());
    }

    @Test
    public void builder_WhenSkuIsNull_ShouldThrowNullPointerException() {
        NullPointerException result = assertThrows(NullPointerException.class,
                () -> OrderItemEntity.builder()
                        .sku(null)
                        .build());

        assertEquals("SKU cannot be null.", result.getMessage());
    }

    @Test
    public void builder_WhenUnitPriceIsNull_ShouldThrowNullPointerException() {

        NullPointerException result = assertThrows(NullPointerException.class,
                () -> OrderItemEntity.builder()
                        .unitPrice(null)
                        .build());

        assertEquals("Price cannot be null.", result.getMessage());
    }

    @ParameterizedTest
    @ValueSource(longs = { 0L, -1L, Long.MIN_VALUE })
    void builder_WhenQuantityIsZeroOrNegative_ShouldRejectItemCreation(long invalidQuantity) {
        var orderItemBuilder = OrderItemEntity.builder()
                .sku("sku")
                .description("description")
                .unitPrice(new BigDecimal("123.00"))
                .quantity(10L);

        Throwable quantityFailure = catchThrowable(() -> orderItemBuilder
                .quantity(invalidQuantity)
                .build());

        assertThat(quantityFailure).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Quantity must be positive.");
        var orderItem = orderItemBuilder.build();
        assertThat(orderItem.getQuantity()).isEqualTo(10L);
        assertThat(orderItem.getLineTotal()).isEqualByComparingTo("1230.00");
    }

    @Test
    public void builder_WhenQuantityIsNull_ShouldThrowNullPointerException() {

        NullPointerException result = assertThrows(NullPointerException.class,
                () -> OrderItemEntity.builder()
                        .quantity(null)
                        .build());

        assertEquals("Quantity cannot be null.", result.getMessage());
    }

    @Test
    public void builder_WhenDescriptionIsNull_ShouldThrowNullPointerException() {

        NullPointerException result = assertThrows(NullPointerException.class,
                () -> OrderItemEntity.builder()
                        .description(null)
                        .build());

        assertEquals("Description cannot be null.", result.getMessage());
    }

    private static OrderEntity createOrderWithStatus(OrderStatus orderStatus) {
        return OrderEntity.builder()
                .customerId(UUID.randomUUID())
                .currency(Currency.MXN)
                .status(orderStatus)
                .build();
    }

    private static OrderItemEntity createOrderItemWithOrderStatus() {
        return OrderItemEntity.builder().sku("sku").description("description").unitPrice(new BigDecimal("123.00"))
                .quantity(10L).build();
    }

}
