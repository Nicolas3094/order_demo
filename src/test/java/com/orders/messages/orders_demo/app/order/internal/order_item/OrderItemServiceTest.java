package com.orders.messages.orders_demo.app.order.internal.order_item;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.mockito.InjectMocks;
import org.mockito.Mock;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.mockito.junit.jupiter.MockitoExtension;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.order.api.CreateOrderItemRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderItemStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderItemNotFoundException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;
import com.orders.messages.orders_demo.app.product.api.ProductResponse;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InsufficientStockException;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InvalidProductException;
import com.orders.messages.orders_demo.app.product.internal.exceptions.ProductNotFoundException;

@ExtendWith(MockitoExtension.class)
public class OrderItemServiceTest {

    private static final String ORDER_ERROR_MESSAGE = "Order could not be found.";
    private static final String ORDER_ITEM_ERROR_MESSAGE = "Order item not found.";
    private static final String DEFAULT_SKU = "sku";
    private static final String DEFAULT_DESCRIPTION = "description";
    private static final BigDecimal DEFAULT_UNIT_PRICE = new BigDecimal("12.00");
    private static final Long DEFAULT_QUANTITY_LONG = 10L;

    @Mock
    private OrderRepository orderRepository;
    @Mock
    private OrderItemRepository orderItemRepository;
    @Mock
    private ProductInternalApi productInternalApi;

    @InjectMocks
    private OrderItemService orderItemService;

    private UUID orderItemId;
    private UUID orderId;

    @BeforeEach
    public void setup() {
        orderId = UUID.randomUUID();
        orderItemId = UUID.randomUUID();
    }

    @Test
    public void getAllOrderItems_WhenOrderFound_ShouldGetAllOrderItems() {
        UUID orderItemId2 = UUID.randomUUID();
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem1 = createOrderItem(orderItemId);
        OrderItemEntity orderItem2 = createOrderItem(orderItemId2, "sku-2");
        order.addItem(orderItem1);
        order.addItem(orderItem2);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        var result = orderItemService.getAllOrderItems(orderId);

        assertEquals(2, result.size());
        assertEquals(orderItem1.getId(), result.get(0).id());
        assertEquals(orderItem2.getId(), result.get(1).id());
    }

    @Test
    public void getAllOrderItems_WhenOrderNotFound_ShouldThrowOrderNotFoundException() {
        when(orderRepository.findById(orderId)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderItemService.getAllOrderItems(orderId));

        assertEquals(ORDER_ERROR_MESSAGE, result.getMessage());
    }

    /*
     * 
     * getOrderItem
     * 
     */

    @Test
    public void getOrderItem_WhenOrderItemFound_ShouldGetOrderItem() {
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));

        OrderItemResponse result = orderItemService.getOrderItem(orderId, orderItemId);

        verify(orderItemRepository).findById(orderItemId);
        assertEquals(orderItem.getId(), result.id());
        assertEquals(orderItem.getOrder().getId(), result.orderId());
    }

    @Test
    public void getOrderItem_WhenOrderItemNotFound_ShouldThrowOrderItemNotFoundException() {
        OrderItemNotFoundException result = assertThrows(OrderItemNotFoundException.class,
                () -> orderItemService.getOrderItem(orderId, orderItemId));

        assertEquals(ORDER_ITEM_ERROR_MESSAGE, result.getMessage());
    }

    /*
     * 
     * createOrderItem
     * 
     */

    @Test
    public void createOrderItem_WhenSkuAlreadyExists_ShouldReturnExistingItemWithIncreasedQuantity() {
        CreateOrderItemRequest request = createOrderItemRequestWithQuantity(3L);
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity existingItem = createOrderItem(orderItemId);
        order.addItem(existingItem);
        ProductResponse product = createProduct(true, 20L);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(product);

        OrderItemResponse result = orderItemService.createOrderItem(orderId, request);

        verify(orderRepository).save(order);
        verify(productInternalApi).validateHasEnoughStock(product, 13L);
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        assertEquals(1, order.getItems().size());
        assertEquals(orderItemId, result.id());
        assertEquals(orderId, result.orderId());
        assertEquals(DEFAULT_SKU, result.sku());
        assertEquals(DEFAULT_UNIT_PRICE, result.unitPrice());
        assertEquals(13L, result.quantity());
        assertEquals(new BigDecimal("156.00"), result.lineTotal());
        assertEquals(new BigDecimal("156.00"), order.getAmountTotal());
    }

    @ParameterizedTest
    @ValueSource(longs = { 1L, 10L })
    void createOrderItem_WhenRepeatedSkuQuantityOverflows_ShouldRejectBeforeSavingOrValidatingNegativeStock(
            long existingQuantity) {
        var createOrderItemRequest = createOrderItemRequestWithQuantity(Long.MAX_VALUE);
        var order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        var existingOrderItem = OrderItemEntity.builder()
                .id(orderItemId)
                .sku(DEFAULT_SKU)
                .description(DEFAULT_DESCRIPTION)
                .unitPrice(DEFAULT_UNIT_PRICE)
                .quantity(existingQuantity)
                .build();
        order.addItem(existingOrderItem);
        var productResponse = createProduct(true, 20L);
        BigDecimal originalOrderTotal = order.getAmountTotal();
        BigDecimal originalLineTotal = existingOrderItem.getLineTotal();
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(productResponse);

        Throwable overflowFailure = catchThrowable(
                () -> orderItemService.createOrderItem(orderId, createOrderItemRequest));

        assertThat(overflowFailure).isInstanceOf(InvalidOrderItemStateException.class);
        verify(orderRepository, never()).save(any(OrderEntity.class));
        verify(productInternalApi, never()).validateHasEnoughStock(any(),
                argThat(quantity -> quantity != null && quantity < 0));
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        assertThat(order.getItems()).containsExactly(existingOrderItem);
        assertThat(existingOrderItem.getQuantity()).isEqualTo(existingQuantity);
        assertThat(existingOrderItem.getLineTotal()).isEqualByComparingTo(originalLineTotal);
        assertThat(order.getAmountTotal()).isEqualByComparingTo(originalOrderTotal);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING_PAYMENT);
    }

    @Test
    void createOrderItem_WhenRepeatedSkuQuantityReachesLongMaximum_ShouldValidateExactStockAndSave() {
        var createOrderItemRequest = createOrderItemRequestWithQuantity(Long.MAX_VALUE - 1);
        var order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        var existingOrderItem = OrderItemEntity.builder()
                .id(orderItemId)
                .sku(DEFAULT_SKU)
                .description(DEFAULT_DESCRIPTION)
                .unitPrice(DEFAULT_UNIT_PRICE)
                .quantity(1L)
                .build();
        order.addItem(existingOrderItem);
        var productResponse = createProduct(true, Long.MAX_VALUE);
        BigDecimal expectedTotal = DEFAULT_UNIT_PRICE.multiply(BigDecimal.valueOf(Long.MAX_VALUE));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(productResponse);

        var orderItemResponse = orderItemService.createOrderItem(orderId, createOrderItemRequest);

        verify(productInternalApi).validateHasEnoughStock(productResponse, Long.MAX_VALUE);
        verify(orderRepository).save(order);
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        assertThat(order.getItems()).containsExactly(existingOrderItem);
        assertThat(orderItemResponse.id()).isEqualTo(orderItemId);
        assertThat(orderItemResponse.quantity()).isEqualTo(Long.MAX_VALUE);
        assertThat(orderItemResponse.lineTotal()).isEqualByComparingTo(expectedTotal);
        assertThat(order.getAmountTotal()).isEqualByComparingTo(expectedTotal);
    }

    @Test
    public void createOrderItem_WhenOrderAndProductFound_ShouldCreateOrderItem() {
        CreateOrderItemRequest request = createOrderItemRequest();
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        ProductResponse product = createProduct(true, 20L);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(product);
        when(orderRepository.save(any(OrderEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        OrderItemResponse result = orderItemService.createOrderItem(orderId, request);

        verify(orderRepository).save(order);
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        assertEquals(order.getId(), result.orderId());
        assertEquals(1, order.getItems().size());
        assertEquals(DEFAULT_SKU, result.sku());
        assertEquals(DEFAULT_DESCRIPTION, result.description());
        assertEquals(DEFAULT_UNIT_PRICE, result.unitPrice());
        assertEquals(DEFAULT_QUANTITY_LONG, result.quantity());

    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, mode = Mode.EXCLUDE, names = { "PENDING_PAYMENT" })
    public void createOrderItem_WhenOrderCannotAcceptPayments_ShouldThrowInvalidOrderStateException(
            OrderStatus status) {
        CreateOrderItemRequest request = createOrderItemRequest();
        OrderEntity order = createOrder(orderId, status);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        InvalidOrderStateException result = assertThrows(InvalidOrderStateException.class,
                () -> orderItemService.createOrderItem(orderId, request));

        verify(productInternalApi, never()).getProductBySku(anyString());
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(orderRepository, never()).save(any(OrderEntity.class));
        assertEquals("Only pending orders can be modified.", result.getMessage());
    }

    @Test
    public void createOrderItem_WhenOrderNotFound_ShouldThrowOrderNotFoundException() {
        CreateOrderItemRequest request = createOrderItemRequest();
        when(orderRepository.findById(orderId)).thenReturn(Optional.empty());

        OrderNotFoundException result = assertThrows(OrderNotFoundException.class,
                () -> orderItemService.createOrderItem(orderId, request));

        verify(orderRepository, never()).save(any(OrderEntity.class));
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        assertEquals(ORDER_ERROR_MESSAGE, result.getMessage());
    }

    @Test
    public void createOrderItem_WhenProductNotFound_ShouldThrowProductNotFoundException() {
        CreateOrderItemRequest request = createOrderItemRequest();
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenThrow(new ProductNotFoundException(DEFAULT_SKU));

        ProductNotFoundException result = assertThrows(ProductNotFoundException.class,
                () -> orderItemService.createOrderItem(orderId, request));

        verify(orderRepository, never()).save(any(OrderEntity.class));
        verify(productInternalApi).getProductBySku(DEFAULT_SKU);
        assertEquals("Product with SKU sku could not be found.", result.getMessage());
    }

    @Test
    public void createOrderItem_WhenProductIsNotActive_ShouldThrowInvalidProductException() {
        CreateOrderItemRequest request = createOrderItemRequest();
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        ProductResponse product = createProduct(false, 20L);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(product);

        doThrow(new InvalidProductException("Product with SKU sku is not active."))
                .when(productInternalApi).validateIsActiveProduct(product);

        InvalidProductException result = assertThrows(InvalidProductException.class,
                () -> orderItemService.createOrderItem(orderId, request));

        verify(orderRepository, never()).save(any(OrderEntity.class));
        verify(productInternalApi).getProductBySku(DEFAULT_SKU);
        assertEquals("Product with SKU sku is not active.", result.getMessage());
    }

    @Test
    public void createOrderItem_WhenProductDoesNotHaveEnoughStock_ShouldThrowInvalidProductException() {
        CreateOrderItemRequest request = createOrderItemRequestWithQuantity(3L);
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        ProductResponse product = createProduct(true, 2L);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(product);
        doThrow(new InsufficientStockException())
                .when(productInternalApi).validateHasEnoughStock(product, 3L);

        InsufficientStockException result = assertThrows(InsufficientStockException.class,
                () -> orderItemService.createOrderItem(orderId, request));

        verify(orderRepository, never()).save(any(OrderEntity.class));
        verify(productInternalApi).getProductBySku(DEFAULT_SKU);
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        assertEquals("Insufficient stock.", result.getMessage());
    }

    @Test
    public void createOrderItem_WhenProductCurrencyDoesNotMatchOrderCurrency_ShouldThrowInvalidProductException() {
        CreateOrderItemRequest request = createOrderItemRequest();
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        ProductResponse product = ProductResponse.builder()
                .quantity(100L)
                .name("product_name")
                .sku(DEFAULT_SKU)
                .description(DEFAULT_DESCRIPTION)
                .price(DEFAULT_UNIT_PRICE)
                .active(true)
                .currency(Currency.USD)
                .build();
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenReturn(product);

        InvalidOrderStateException result = assertThrows(InvalidOrderStateException.class,
                () -> orderItemService.createOrderItem(orderId, request));

        verify(orderRepository, never()).save(any(OrderEntity.class));
        verify(productInternalApi).getProductBySku(DEFAULT_SKU);
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        assertEquals("Product currency USD does not match order currency MXN.", result.getMessage());
    }

    /*
     * 
     * deleteOrderItem
     * 
     */

    @Test
    public void deleteOrderItem_WhenOrderItemAndProductAreFound_ShouldDeleteOrderItem() {
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));

        orderItemService.deleteOrderItem(orderId, orderItemId);

        verify(orderItemRepository).findById(orderItemId);
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderRepository).save(order);
        verify(orderItemRepository, never()).delete(any(OrderItemEntity.class));
        assertEquals(0, order.getItems().size());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, mode = Mode.EXCLUDE, names = { "PENDING_PAYMENT" })
    public void deleteOrderItem_WhenOrderCannotAcceptPayments_ShouldThrowInvalidOrderStateException(
            OrderStatus status) {
        OrderEntity order = createOrder(orderId, status);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));

        InvalidOrderStateException result = assertThrows(InvalidOrderStateException.class,
                () -> orderItemService.deleteOrderItem(orderId, orderItemId));

        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderRepository, never()).save(any(OrderEntity.class));
        assertEquals("Only pending orders can be modified.", result.getMessage());
    }

    @Test
    public void deleteOrderItem_WhenOrderItemNotFound_ShouldThrowOrderItemNotFoundException() {

        OrderItemNotFoundException result = assertThrows(OrderItemNotFoundException.class,
                () -> orderItemService.deleteOrderItem(orderId, orderItemId));

        verify(orderItemRepository, never()).delete(any(OrderItemEntity.class));
        assertEquals(ORDER_ITEM_ERROR_MESSAGE, result.getMessage());
    }

    @Test
    void deleteOrderItem_WhenProductIsUnavailable_ShouldStillRemoveItemWithoutCallingProduct() {
        var order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        var item = createOrderItem(orderItemId);
        order.addItem(item);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(item));

        orderItemService.deleteOrderItem(orderId, orderItemId);

        assertEquals(0, order.getItems().size());
        verify(orderRepository).save(order);
        verifyNoInteractions(productInternalApi);
    }

    @Test
    public void deleteOrderItem_WhenOrderIdNotEqual_ShouldThrowOrderItemNotFoundException() {
        UUID differentOrderId = UUID.randomUUID();
        OrderEntity order = createOrder(differentOrderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));

        OrderItemNotFoundException result = assertThrows(OrderItemNotFoundException.class,
                () -> orderItemService.deleteOrderItem(orderId, orderItemId));

        verify(orderItemRepository, never()).delete(any(OrderItemEntity.class));
        assertEquals(ORDER_ITEM_ERROR_MESSAGE, result.getMessage());
    }

    @ParameterizedTest
    @CsvSource({ "22, 264.00, 384.00", "2, 24.00, 144.00", "10, 120.00, 240.00" })
    public void changeQuantity_WhenOrderHasMultipleItems_ShouldRecalculateOrderTotal(
            long quantity, BigDecimal expectedLineTotal, BigDecimal expectedOrderTotal) {
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity item = createOrderItem(orderItemId);
        order.addItem(item);
        order.addItem(createOrderItem(UUID.randomUUID(), "sku-2"));
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(item));
        when(orderItemRepository.save(item)).thenReturn(item);

        OrderItemResponse result = orderItemService.changeQuantity(orderId, orderItemId, quantity);

        assertEquals(expectedLineTotal, result.lineTotal());
        assertEquals(expectedOrderTotal, order.getAmountTotal());
        assertEquals(new BigDecimal("120.00"), order.getItems().get(1).getLineTotal());
    }

    /*
     * 
     * changeQuantity
     * 
     */

    // 22 - 10 = 12 > 0 -> product stock should decrease by 12
    @Test
    public void changeQuantity_WhenQuantityIncreases_ShouldValidateWithoutChangingStock() {
        Long newQuantity = 22L;
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));
        when(orderItemRepository.save(any(OrderItemEntity.class))).thenAnswer(invoke -> invoke.getArgument(0));

        OrderItemResponse result = orderItemService.changeQuantity(orderId, orderItemId, newQuantity);

        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderItemRepository).findById(orderItemId);
        verify(orderItemRepository).save(orderItem);
        assertEquals(orderItemId, result.id());
        assertEquals(newQuantity, result.quantity());
    }

    // 2 - 10 = -8 < 0 -> product stock should increase by 8
    @Test
    public void changeQuantity_WhenQuantityDecreases_ShouldValidateWithoutChangingStock() {
        Long newQuantity = 2L;
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));
        when(orderItemRepository.save(any(OrderItemEntity.class))).thenAnswer(invoke -> invoke.getArgument(0));

        OrderItemResponse result = orderItemService.changeQuantity(orderId, orderItemId, newQuantity);

        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderItemRepository).findById(orderItemId);
        verify(orderItemRepository).save(orderItem);
        assertEquals(orderItemId, result.id());
        assertEquals(newQuantity, result.quantity());
    }

    // 10 - 10 = 0 -> product stock should not change.
    @Test
    public void changeQuantity_WhenQuantityDifferenceIsZero_ShouldNotChangeProductStock() {
        Long newQuantity = 10L;
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));
        when(orderItemRepository.save(any(OrderItemEntity.class))).thenAnswer(invoke -> invoke.getArgument(0));

        OrderItemResponse result = orderItemService.changeQuantity(orderId, orderItemId, newQuantity);

        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderItemRepository).findById(orderItemId);
        verify(orderItemRepository).save(orderItem);
        assertEquals(orderItemId, result.id());
        assertEquals(DEFAULT_QUANTITY_LONG, result.quantity());
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, mode = Mode.EXCLUDE, names = { "PENDING_PAYMENT" })
    public void changeQuantity_WhenOrderCannotAcceptPayments_ShouldThrowInvalidOrderStateException(
            OrderStatus status) {
        OrderEntity order = createOrder(orderId, status);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));

        InvalidOrderStateException result = assertThrows(InvalidOrderStateException.class,
                () -> orderItemService.changeQuantity(orderId, orderItemId, 22L));

        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderItemRepository, never()).save(any(OrderItemEntity.class));

        assertEquals("Only pending orders can be modified.", result.getMessage());
    }

    @Test
    void changeQuantity_WhenLookupFails_ShouldPreserveQuantity() {
        var order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        var item = createOrderItem(orderItemId);
        order.addItem(item);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(item));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenThrow(new ProductNotFoundException(DEFAULT_SKU));

        assertThrows(ProductNotFoundException.class, () -> orderItemService.changeQuantity(orderId, orderItemId, 2L));

        assertEquals(DEFAULT_QUANTITY_LONG, item.getQuantity());
        verify(orderItemRepository, never()).save(any(OrderItemEntity.class));
    }

    @Test
    void changeQuantity_WhenProductIsMissing_ShouldReject() {
        var order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        var item = createOrderItem(orderItemId);
        order.addItem(item);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(item));
        when(productInternalApi.getProductBySku(DEFAULT_SKU)).thenThrow(new ProductNotFoundException(DEFAULT_SKU));

        assertThrows(ProductNotFoundException.class, () -> orderItemService.changeQuantity(orderId, orderItemId, 2L));

        assertEquals(DEFAULT_QUANTITY_LONG, item.getQuantity());
        verify(orderItemRepository, never()).save(any(OrderItemEntity.class));
    }

    @Test
    public void changeQuantity_WhenInsufficientProductStock_ShouldThrowInvalidProductException() {
        Long newQuantity = 200L;
        OrderEntity order = createOrder(orderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));
        doThrow(new InsufficientStockException())
                .when(productInternalApi).validateHasEnoughStock(any(), eq(newQuantity));

        InsufficientStockException result = assertThrows(InsufficientStockException.class,
                () -> orderItemService.changeQuantity(orderId, orderItemId, newQuantity));

        verify(productInternalApi, never()).decreaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(productInternalApi, never()).increaseProductStock(anyString(), anyLong());
        verify(orderItemRepository, never()).save(any(OrderItemEntity.class));
        assertEquals(DEFAULT_QUANTITY_LONG, orderItem.getQuantity());
        assertEquals("Insufficient stock.", result.getMessage());
    }

    @Test
    public void changeQuantity_WhenOrderItemNotFound_ShouldThrowOrderItemNotFoundException() {
        Long newQuantity = 22L;

        OrderItemNotFoundException result = assertThrows(OrderItemNotFoundException.class,
                () -> orderItemService.changeQuantity(orderId, orderItemId, newQuantity));

        verify(orderItemRepository, never()).save(any(OrderItemEntity.class));
        assertEquals(ORDER_ITEM_ERROR_MESSAGE, result.getMessage());
    }

    @Test
    public void changeQuantity_WhenOrderIdNotEqual_ShouldThrowOrderItemNotFoundException() {
        Long newQuantity = 22L;
        UUID differentOrderId = UUID.randomUUID();
        OrderEntity order = createOrder(differentOrderId, OrderStatus.PENDING_PAYMENT);
        OrderItemEntity orderItem = createOrderItem(orderItemId);
        order.addItem(orderItem);
        when(orderItemRepository.findById(orderItemId)).thenReturn(Optional.of(orderItem));

        OrderItemNotFoundException result = assertThrows(OrderItemNotFoundException.class,
                () -> orderItemService.changeQuantity(orderId, orderItemId, newQuantity));

        verify(orderItemRepository, never()).save(any(OrderItemEntity.class));
        assertEquals(ORDER_ITEM_ERROR_MESSAGE, result.getMessage());
    }

    private static CreateOrderItemRequest createOrderItemRequestWithQuantity(Long quantity) {
        return new CreateOrderItemRequest(DEFAULT_SKU, quantity);
    }

    private static CreateOrderItemRequest createOrderItemRequest() {
        return new CreateOrderItemRequest(DEFAULT_SKU, DEFAULT_QUANTITY_LONG);
    }

    private static ProductResponse createProduct(boolean isActive, Long stock) {
        return ProductResponse.builder()
                .id(UUID.randomUUID())
                .quantity(stock)
                .name("product_name")
                .sku(DEFAULT_SKU)
                .description(DEFAULT_DESCRIPTION)
                .price(DEFAULT_UNIT_PRICE)
                .active(isActive)
                .currency(Currency.MXN)
                .build();
    }

    private static OrderItemEntity createOrderItem(UUID orderItemId) {
        return createOrderItem(orderItemId, DEFAULT_SKU);
    }

    private static OrderItemEntity createOrderItem(UUID orderItemId, String sku) {
        return OrderItemEntity.builder()
                .id(orderItemId)
                .sku(sku)
                .description(DEFAULT_DESCRIPTION)
                .unitPrice(DEFAULT_UNIT_PRICE)
                .quantity(DEFAULT_QUANTITY_LONG)
                .build();

    }

    private static OrderEntity createOrder(UUID orderId, OrderStatus orderStatus) {
        return OrderEntity.builder()
                .id(orderId)
                .customerId(UUID.randomUUID())
                .currency(Currency.MXN)
                .status(orderStatus)
                .build();
    }

}
