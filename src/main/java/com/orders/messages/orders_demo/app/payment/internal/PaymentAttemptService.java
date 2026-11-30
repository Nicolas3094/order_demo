package com.orders.messages.orders_demo.app.payment.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.stripe.exception.StripeException;

/**
 * Provides payment queries and delegates creation and state transitions to their services.
 * Creation and transition services own their transaction boundaries.
 * No external payment provider is contacted by this facade.
 */
@Service
public class PaymentAttemptService {

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final PaymentCheckoutService paymentCheckoutService;

    /**
     * Creates the facade for payment queries, creation, and state transitions.
     *
     * @param paymentAttemptRepository        payment queries
     * @param orderInternalApi                order existence validation
     * @param paymentAttemptCreationService   creation, stock reservation, and idempotency recovery
     * @param paymentAttemptTransitionService payment transitions and notification recovery
     */
    public PaymentAttemptService(
            PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi,
            PaymentCheckoutService paymentCheckoutService) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.paymentCheckoutService = paymentCheckoutService;
    }

    public PaymentCheckoutResponse initializeCheckout(UUID orderId, CreatePaymentAttemptRequest paymentRequest) {
        try {
            return paymentCheckoutService.createCheckout(orderId, paymentRequest);
        } catch (StripeException e) {
            throw new InvalidPaymentStateException("Uncertain stripe exception.");
        }
    }

    /**
     * Returns all payment attempts for an existing order.
     *
     * @param orderId order whose attempts are requested
     * @return the order's attempts, or an empty list when it has none
     * @throws OrderNotFoundException if the order does not exist
     */
    public List<PaymentAttemptResponse> getAllPayments(UUID orderId) {
        orderInternalApi.validateOrderExists(orderId);

        return paymentAttemptRepository.findByOrderId(orderId).stream()
                .map(PaymentAttemptMapper::toResponse)
                .toList();
    }

    /**
     * Returns an attempt only when it belongs to the requested order.
     *
     * @param orderId   expected owner order
     * @param paymentId requested attempt
     * @return the matching payment response
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     */
    public PaymentAttemptResponse getPaymentAttempt(UUID orderId, UUID paymentId) {
        return PaymentAttemptMapper.toResponse(findPaymentAttempt(orderId, paymentId));
    }

    /**
     * Loads an attempt and checks its order association.
     * Uses the same exception for a missing attempt and an attempt owned by another order.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt to load
     * @return the matching payment entity
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     */
    private PaymentAttemptEntity findPaymentAttempt(UUID orderId, UUID paymentId) {
        PaymentAttemptEntity paymentAttempt = paymentAttemptRepository.findById(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (!orderId.equals(paymentAttempt.getOrderId())) {
            throw new PaymentNotFoundException();
        }

        return paymentAttempt;
    }

}
