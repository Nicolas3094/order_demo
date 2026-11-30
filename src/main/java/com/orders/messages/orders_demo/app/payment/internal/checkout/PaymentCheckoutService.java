package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.stripe.exception.StripeException;

/** Coordinates committed local payment preparation, external checkout, and committed association. */
@Service
public class PaymentCheckoutService {
    private final PaymentAttemptCreationService paymentCreationService;
    private final PaymentCheckoutStateService checkoutStateService;
    private final StripeCheckoutService stripeCheckoutService;

    public PaymentCheckoutService(PaymentAttemptCreationService paymentCreationService,
            PaymentCheckoutStateService checkoutStateService, StripeCheckoutService stripeCheckoutService) {
        this.paymentCreationService = paymentCreationService;
        this.checkoutStateService = checkoutStateService;
        this.stripeCheckoutService = stripeCheckoutService;
    }

    /**
     * Creates or reuses an attempt, prepares PROCESSING in a short transaction, calls Stripe without
     * a database transaction, then stores the checkout in another transaction before returning its URL.
     * Existing associations skip the external request. Retries use the same local attempt ID and thus
     * the same Stripe idempotency key even after timeouts or association failures.
     *
     * <p>
     * Failures do not imply that no session exists remotely. They propagate without cancelling
     * the attempt or restoring stock. This coordinator is not yet exposed through an HTTP endpoint.
     * </p>
     *
     * @param orderId              order to pay; caller must enforce ownership and email verification
     * @param createPaymentRequest local provider choice and idempotency key
     * @return the checkout association committed to the local database
     * @throws IllegalStateException        if called inside an existing database transaction
     * @throws InvalidPaymentStateException if provider or payment state is incompatible
     * @throws StripeException              if the external request fails, including uncertain connection outcomes
     */
    public PaymentCheckoutResponse createCheckout(UUID orderId, CreatePaymentAttemptRequest createPaymentRequest)
            throws StripeException {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Checkout coordination must run outside a database transaction.");
        }

        Objects.requireNonNull(orderId, "Order ID is required.");
        Objects.requireNonNull(createPaymentRequest, "Payment request is required.");

        if (PaymentProvider.STRIPE != createPaymentRequest.provider()) {
            throw new InvalidPaymentStateException("Checkout is currently supported only for STRIPE.");
        }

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

        var stripeCheckoutResponse = stripeCheckoutService.createCheckoutSession(
                new StripeCheckoutRequest(
                        checkoutData.paymentAttemptId(), checkoutData.amount(), checkoutData.currency()));

        return checkoutStateService.associateCheckout(
                orderId,
                checkoutData.paymentAttemptId(),
                checkoutData.provider(),
                stripeCheckoutResponse.sessionId(),
                stripeCheckoutResponse.checkoutUrl());
    }
}
