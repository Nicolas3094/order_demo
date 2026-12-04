package com.orders.messages.orders_demo.app.order.internal.order_item;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.security.CustomerAccessPolicy;
import com.orders.messages.orders_demo.app.order.api.CreateOrderItemRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemChangeQuantityRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemChangeUnitPriceRequest;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderService;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/orders/{orderId}/items")
public class OrderItemController {

    private final OrderItemService orderItemService;
    private final OrderService orderService;
    private final CustomerAccessPolicy customerAccessPolicy;

    public OrderItemController(OrderItemService orderItemService, CustomerAccessPolicy customerAccessPolicy,
            OrderService orderService) {
        this.orderItemService = orderItemService;
        this.orderService = orderService;
        this.customerAccessPolicy = customerAccessPolicy;
    }

    @GetMapping
    public ResponseEntity<List<OrderItemResponse>> getAllOrderItems(@PathVariable UUID orderId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        var orderResponse = orderService.getOrder(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(orderItemService.getAllOrderItems(orderId));
    }

    @GetMapping("/{orderItemId}")
    public ResponseEntity<OrderItemResponse> getOrderItem(
            @PathVariable UUID orderId,
            @PathVariable UUID orderItemId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderService.getOrder(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(orderItemService.getOrderItem(orderId, orderItemId));
    }

    @PostMapping
    public ResponseEntity<OrderItemResponse> createOrderItem(
            @PathVariable UUID orderId,
            @Valid @RequestBody CreateOrderItemRequest itemRequest,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderService.getOrder(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(orderItemService.createOrderItem(orderId, itemRequest));
    }

    @DeleteMapping("/{orderItemId}")
    public ResponseEntity<Void> deleteOrderItem(
            @PathVariable UUID orderId,
            @PathVariable UUID orderItemId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderService.getOrder(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        orderItemService.deleteOrderItem(orderId, orderItemId);

        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/{orderItemId}/price")
    public ResponseEntity<OrderItemResponse> changeUnitPrice(
            @PathVariable UUID orderId,
            @PathVariable UUID orderItemId,
            @Valid @RequestBody OrderItemChangeUnitPriceRequest itemChangeUnitPriceRequest) {
        return ResponseEntity.ok(orderItemService.changeUnitPrice(
                orderId,
                orderItemId,
                itemChangeUnitPriceRequest.unitPrice()));
    }

    @PatchMapping("/{orderItemId}/quantity")
    public ResponseEntity<OrderItemResponse> changeQuantity(
            @PathVariable UUID orderId,
            @PathVariable UUID orderItemId,
            @Valid @RequestBody OrderItemChangeQuantityRequest orderItemChangeQuantityRequest,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderService.getOrder(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(orderItemService.changeQuantity(
                orderId,
                orderItemId,
                orderItemChangeQuantityRequest.quanity()));
    }

}
