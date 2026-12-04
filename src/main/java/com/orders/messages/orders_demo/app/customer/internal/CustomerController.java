package com.orders.messages.orders_demo.app.customer.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.orders.messages.orders_demo.app.auth.api.AuthenticatedUser;
import com.orders.messages.orders_demo.app.auth.internal.security.CustomerAccessPolicy;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;


@RestController
@RequestMapping("api/v1/customers")
public class CustomerController {

    private final CustomerService customerService;
    private final CustomerAccessPolicy customerAccessPolicy;

    public CustomerController(CustomerService customerService, CustomerAccessPolicy customerAccessPolicy) {
        this.customerService = customerService;
        this.customerAccessPolicy = customerAccessPolicy;
    }

    @GetMapping
    public ResponseEntity<List<CustomerResponse>> getAllCustomers() {
        return ResponseEntity.ok(customerService.getAllCustomers());
    }

    @GetMapping("/{id}")
    public ResponseEntity<CustomerResponse> getCustomer(@PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, id);

        return ResponseEntity.ok(customerService.getCustomer(id));
    }

    @PatchMapping("/{id}/activate")
    public ResponseEntity<CustomerResponse> activateCustomer(@PathVariable UUID id) {
        return ResponseEntity.ok(customerService.activateCustomer(id));
    }

    @PatchMapping("/{id}/block")
    public ResponseEntity<CustomerResponse> blockCustomer(@PathVariable UUID id) {
        return ResponseEntity.ok(customerService.deactivateCustomer(id));
    }

}
