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
import com.orders.messages.orders_demo.app.payment.api.PaymentFailedRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentSucceededRequest;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/v1/orders/{orderId}/payments")
public class PaymentAttemptController {

    private final PaymentAttemptService paymentAttemptService;
    private final OrderInternalApi orderInternalApi;
    private final CustomerAccessPolicy customerAccessPolicy;
    private final PaymentAttemptCreationService paymentAttemptCreationService;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;

    public PaymentAttemptController(
            PaymentAttemptService paymentAttemptService,
            OrderInternalApi orderInternalApi,
            CustomerAccessPolicy customerAccessPolicy,
            PaymentAttemptCreationService paymentAttemptCreationService,
            PaymentAttemptTransitionService paymentAttemptTransitionService) {
        this.paymentAttemptService = paymentAttemptService;
        this.orderInternalApi = orderInternalApi;
        this.customerAccessPolicy = customerAccessPolicy;
        this.paymentAttemptCreationService = paymentAttemptCreationService;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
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
    public ResponseEntity<PaymentAttemptResponse> createPayment(
            @PathVariable UUID orderId,
            @Valid @RequestBody CreatePaymentAttemptRequest paymentRequest,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        var orderResponse = orderInternalApi.getOrderById(orderId);

        customerAccessPolicy.requireOwner(authenticatedUser, orderResponse.customerId());
        customerAccessPolicy.requireVerifiedEmail(authenticatedUser);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(paymentAttemptCreationService.createPaymentAttempt(orderId, paymentRequest));
    }

    // TODO: Replace manual state transition with payment gateway webhook. This
    // endpoint is temporary for development and testing purposes.
    @PatchMapping("/{paymentId}/processing")
    public ResponseEntity<PaymentAttemptResponse> startProcessing(
            @PathVariable UUID orderId,
            @PathVariable UUID paymentId) {
        return ResponseEntity.ok(paymentAttemptTransitionService.startProcessing(orderId, paymentId));
    }

    // TODO: Replace manual stat
    // ion with payment gateway webhook. The
    // payment provider will notify successful payments asynchronously.
    @PatchMapping("/{paymentId}/succeeded")
    public ResponseEntity<PaymentAttemptResponse> markPaymentAsSucceeded(
            @PathVariable UUID orderId,
            @PathVariable UUID paymentId,
            @RequestBody PaymentSucceededRequest paymentSucceededRequest) {
        return ResponseEntity.ok(
                paymentAttemptTransitionService.markAsSucceeded(
                        orderId, paymentId,
                        paymentSucceededRequest.providerRef()));
    }

    // TODO: Replace manual state transition with payment gateway webhook. Failure
    // information will come directly from the payment provider.
    @PatchMapping("/{paymentId}/failed")
    public ResponseEntity<PaymentAttemptResponse> markPaymentAsFailed(
            @PathVariable UUID orderId,
            @PathVariable UUID paymentId,
            @RequestBody PaymentFailedRequest paymentFailedRequest) {
        return ResponseEntity.ok(
                paymentAttemptTransitionService.markAsFailed(
                        orderId, paymentId, paymentFailedRequest.code(),
                        paymentFailedRequest.errorMessage()));
    }

    @PatchMapping("/{paymentId}/cancel")
    public ResponseEntity<PaymentAttemptResponse> markPaymentAsCancelled(
            @PathVariable UUID orderId,
            @PathVariable UUID paymentId,
            @AuthenticationPrincipal AuthenticatedUser authenticatedUser) {
        var orderResponse = orderInternalApi.getOrderById(orderId);

        customerAccessPolicy.requireOwnerOrAdmin(authenticatedUser, orderResponse.customerId());

        return ResponseEntity.ok(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId));
    }

}
