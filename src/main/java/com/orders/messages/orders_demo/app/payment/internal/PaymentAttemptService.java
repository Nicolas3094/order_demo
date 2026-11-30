package com.orders.messages.orders_demo.app.payment.internal;

import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;

import jakarta.transaction.Transactional;

/**
 * Coordinates local payment attempts, order transitions, and stock
 * reservations.
 * No external payment provider is called by this service.
 */
@Service
public class PaymentAttemptService {

    private static final Duration PAYMENT_LIFETIME = Duration.ofMinutes(15);

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final ProductInternalApi productInternalApi;
    private final PaymentAttemptCreationService paymentAttemptCreationService;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;

    public PaymentAttemptService(
            PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi,
            ProductInternalApi productInternalApi,
            PaymentAttemptCreationService paymentAttemptCreationService,
            PaymentAttemptTransitionService paymentAttemptTransitionService) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.productInternalApi = productInternalApi;
        this.paymentAttemptCreationService = paymentAttemptCreationService;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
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

    public PaymentAttemptResponse createPaymentAttempt(UUID orderId, CreatePaymentAttemptRequest paymentRequest) {
        return paymentAttemptCreationService.createPaymentAttempt(orderId, paymentRequest);
    }

    public PaymentAttemptResponse startProcessing(UUID orderId, UUID paymentId) {
        return paymentAttemptTransitionService.startProcessing(orderId, paymentId);
    }

    public PaymentAttemptResponse markAsSucceeded(UUID orderId, UUID paymentId, String providerRef) {
        return paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, providerRef);
    }

    public PaymentAttemptResponse markAsFailed(UUID orderId, UUID paymentId, Integer code, String errorMessage) {
        return paymentAttemptTransitionService.markAsFailed(orderId, paymentId, code, errorMessage);
    }

    public PaymentAttemptResponse markAsCancelled(UUID orderId, UUID paymentId) {
        return paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
    }

    /**
     * Cancels a CREATED attempt without a provider reference when its 15-minute
     * reservation deadline is reached, including the exact deadline instant.
     * Restores stock and returns the order to {@code PENDING_PAYMENT} in one transaction.
     *
     * @param paymentId      attempt to evaluate
     * @param evaluationTime shared evaluation instant supplied by the expiration job
     * @return true if cancelled; false if missing, not CREATED, externally referenced, or not yet due
     * @throws NullPointerException       if evaluationTime is null
     * @throws InvalidOrderStateException if the order cannot return to pending payment
     */
    @Transactional
    public boolean expirePaymentAttemptIfDue(UUID paymentId, Instant evaluationTime) {
        Objects.requireNonNull(evaluationTime, "Evaluation time must not be null.");
        Optional<PaymentAttemptEntity> paymentOpt = paymentAttemptRepository.findById(paymentId);
        if (paymentOpt.isEmpty()) {
            return false;
        }

        PaymentAttemptEntity payment = paymentOpt.get();
        if (payment.getStatus() != PaymentStatus.CREATED || payment.getProviderRef() != null
                || !hasReachedPaymentDeadline(payment, evaluationTime)) {
            return false;
        }

        payment.cancel();
        increaseStock(payment.getOrderId());
        orderInternalApi.markAsPending(payment.getOrderId());
        paymentAttemptRepository.save(payment);
        return true;
    }

    /**
     * Compares the evaluation time with creation time plus the payment lifetime.
     * This helper checks time only; it does not validate state or provider references.
     *
     * @param payment        attempt providing the creation instant
     * @param evaluationTime instant to compare with the deadline
     * @return true when the evaluation time equals or follows the deadline
     */
    private boolean hasReachedPaymentDeadline(PaymentAttemptEntity payment, Instant evaluationTime) {
        return !evaluationTime.isBefore(payment.getCreatedAt().plus(PAYMENT_LIFETIME));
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

    /**
     * Restores each order item's quantity through the product module.
     * The caller supplies the transaction so partial restoration can be rolled back.
     *
     * @param orderId order whose reserved quantities are restored
     */
    private void increaseStock(UUID orderId) {
        for (var orderItem : orderInternalApi.getAllOrderItemsFromOrder(orderId)) {
            productInternalApi.increaseProductStock(orderItem.sku(), orderItem.quantity());
        }
    }
}
