package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;

/** Coordinates committed local payment preparation, external checkout, and committed association. */
@Service
public class PaymentCheckoutService {
    private final PaymentAttemptCreationService paymentCreationService;
    private final PaymentCheckoutStateService checkoutStateService;
    private final CheckoutProviderGatewayResolver checkoutGatewayResolver;

    public PaymentCheckoutService(PaymentAttemptCreationService paymentCreationService,
            PaymentCheckoutStateService checkoutStateService, CheckoutProviderGatewayResolver checkoutGatewayResolver) {
        this.paymentCreationService = paymentCreationService;
        this.checkoutStateService = checkoutStateService;
        this.checkoutGatewayResolver = checkoutGatewayResolver;
    }

    /**
     * Creates or reuses an attempt, prepares PROCESSING in a short transaction, calls the provider without
     * a database transaction, then stores the checkout in another transaction before returning its URL.
     * Existing associations skip the external request. Retries use the same local attempt ID and thus
     * the same provider idempotency key even after timeouts or association failures.
     *
     * <p>
     * Failures do not imply that no session exists remotely. They propagate without cancelling
     * the attempt or restoring stock. Retries use the stored request and stop after the safe recovery window.
     * </p>
     *
     * @param orderId              order to pay; caller must enforce ownership and email verification
     * @param createPaymentRequest local provider choice and idempotency key
     * @return the checkout association committed to the local database
     * @throws IllegalStateException        if called inside an existing database transaction
     * @throws InvalidPaymentStateException if provider or payment state is incompatible
     * @throws PaymentProviderException     if the external request fails, including uncertain connection outcomes
     */
    public PaymentCheckoutResponse createCheckout(UUID orderId, CreatePaymentAttemptRequest createPaymentRequest) {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Checkout coordination must run outside a database transaction.");
        }

        Objects.requireNonNull(orderId, "Order ID is required.");
        Objects.requireNonNull(createPaymentRequest, "Payment request is required.");

        var gateway = checkoutGatewayResolver.resolve(createPaymentRequest.provider());

        var paymentResponse = paymentCreationService.createPaymentAttempt(orderId, createPaymentRequest);

        var checkoutData = checkoutStateService.prepareCheckout(
                orderId, paymentResponse.id(), createPaymentRequest.provider());

        if (checkoutData.providerCheckoutId() != null) {
            return new PaymentCheckoutResponse(
                    checkoutData.paymentAttemptId(),
                    checkoutData.provider(),
                    checkoutData.providerCheckoutId(),
                    checkoutData.checkoutUrl());
        }

        var checkoutResult = gateway.createCheckout(checkoutData.checkoutRequest());

        return checkoutStateService.associateCheckout(
                orderId,
                checkoutData.paymentAttemptId(),
                checkoutData.provider(),
                checkoutResult.providerCheckoutId(),
                checkoutResult.checkoutUrl());
    }
}
