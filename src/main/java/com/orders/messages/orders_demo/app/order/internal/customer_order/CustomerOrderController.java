package com.orders.messages.orders_demo.app.order.internal.customer_order;

import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort.Direction;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.security.CustomerAccessPolicy;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;

@RestController
@RequestMapping("/api/v1/customers/{customerId}/orders")
public class CustomerOrderController {

    private final CustomerOrderService customerOrderService;
    private final CustomerAccessPolicy customerAccessPolicy;

    public CustomerOrderController(CustomerOrderService customerOrderService,
            CustomerAccessPolicy customerAccessPolicy) {
        this.customerOrderService = customerOrderService;
        this.customerAccessPolicy = customerAccessPolicy;
    }

    @GetMapping("/{orderId}")
    public ResponseEntity<OrderResponse> getOrders(
            @PathVariable UUID orderId,
            @PathVariable UUID customerId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, customerId);

        return ResponseEntity.ok(customerOrderService.getOrder(orderId, customerId));
    }

    @GetMapping
    public ResponseEntity<Page<OrderResponse>> getCustomerOrders(
            @PathVariable UUID customerId,
            @RequestParam(name = "status", required = false) OrderStatus orderStatus,
            @PageableDefault(size = 15, sort = "createdAt", direction = Direction.DESC) Pageable pageable,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, customerId);

        return ResponseEntity.ok(customerOrderService.getCustomerOrders(customerId, orderStatus, pageable));
    }
}
