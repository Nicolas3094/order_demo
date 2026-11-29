package com.orders.messages.orders_demo.app.order.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.security.CustomerAccessPolicy;
import com.orders.messages.orders_demo.app.order.api.CreateOrderRequest;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;

import jakarta.validation.Valid;

@RestController
@RequestMapping("api/v1/orders")
public class OrderController {

    private final OrderService orderService;
    private final CustomerAccessPolicy customerAccessPolicy;

    public OrderController(OrderService orderService, CustomerAccessPolicy customerAccessPolicy) {
        this.orderService = orderService;
        this.customerAccessPolicy = customerAccessPolicy;
    }

    @GetMapping
    public ResponseEntity<List<OrderResponse>> getAllOrders() {
        return ResponseEntity.ok(orderService.getAllOrders());
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderResponse> getOrder(@PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        var orderResponse = orderService.getOrder(id);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(orderResponse);
    }

    @PostMapping
    public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody CreateOrderRequest createOrderRequest,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, createOrderRequest.customerId());
        customerAccessPolicy.requireVerifiedEmail(authenticatedUser);

        var result = orderService.createOrReuseOrder(createOrderRequest);

        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(result.order());
    }

    @PatchMapping("/{id}/cancel")
    public ResponseEntity<OrderResponse> cancelOrder(@PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        var orderResponse = orderService.getOrder(id);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(orderService.cancelOrder(id));
    }

    @PatchMapping("/{id}/expire")
    public ResponseEntity<OrderResponse> expireOrder(@PathVariable UUID id) {
        return ResponseEntity.ok(orderService.expireOrder(id));
    }

    @PatchMapping("/{id}/refund")
    public ResponseEntity<OrderResponse> refundOrder(@PathVariable UUID id) {
        return ResponseEntity.ok(orderService.refundOrder(id));
    }

}
