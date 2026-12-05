package com.orders.messages.orders_demo.app.payment.internal;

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
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.internal.cancellation.PaymentCancellationService;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/orders/{orderId}/payments")
public class PaymentAttemptController {

    private final PaymentAttemptService paymentAttemptService;
    private final OrderInternalApi orderInternalApi;
    private final CustomerAccessPolicy customerAccessPolicy;
    private final PaymentCancellationService paymentCancellationService;

    public PaymentAttemptController(
            PaymentAttemptService paymentAttemptService,
            OrderInternalApi orderInternalApi,
            CustomerAccessPolicy customerAccessPolicy,
            PaymentCancellationService paymentCancellationService) {
        this.paymentAttemptService = paymentAttemptService;
        this.orderInternalApi = orderInternalApi;
        this.customerAccessPolicy = customerAccessPolicy;
        this.paymentCancellationService = paymentCancellationService;
    }

    @GetMapping
    public ResponseEntity<List<PaymentAttemptResponse>> getAllPayments(
            @PathVariable UUID orderId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderInternalApi.getOrderById(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(paymentAttemptService.getAllPayments(orderId));
    }

    @GetMapping("/{paymentId}")
    public ResponseEntity<PaymentAttemptResponse> getPayment(@PathVariable UUID orderId,
            @PathVariable UUID paymentId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderInternalApi.getOrderById(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(paymentAttemptService.getPaymentAttempt(orderId, paymentId));
    }

    @PostMapping
    public ResponseEntity<PaymentCheckoutResponse> createPayment(
            @PathVariable UUID orderId,
            @Valid @RequestBody CreatePaymentAttemptRequest paymentRequest,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {

        var orderResponse = orderInternalApi.getOrderById(orderId);

        customerAccessPolicy.requireOwner(authenticatedUser, orderResponse.customerId());
        customerAccessPolicy.requireVerifiedEmail(authenticatedUser);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(paymentAttemptService.initializeCheckout(orderId, paymentRequest));
    }

    @PatchMapping("/{paymentId}/cancel")
    public ResponseEntity<PaymentAttemptResponse> markPaymentAsCancelled(
            @PathVariable UUID orderId,
            @PathVariable UUID paymentId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        var orderResponse = orderInternalApi.getOrderById(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(paymentCancellationService.cancelPayment(orderId, paymentId));
    }

    /** Requests a full refund. Access to this endpoint is restricted to administrators by security configuration. */
    @PostMapping("/{paymentId}/refunds")
    public ResponseEntity<PaymentRefundResponse> requestRefund(
            @PathVariable UUID orderId,
            @PathVariable UUID paymentId) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(paymentAttemptService.requestRefund(orderId, paymentId));
    }

}
