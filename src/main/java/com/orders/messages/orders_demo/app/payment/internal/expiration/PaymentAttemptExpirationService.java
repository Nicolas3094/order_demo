package com.orders.messages.orders_demo.app.payment.internal.expiration;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;

@Service
public class PaymentAttemptExpirationService {
    private static final Duration PAYMENT_LIFETIME = Duration.ofMinutes(15);

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final ProductInternalApi productInternalApi;

    public PaymentAttemptExpirationService(PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi,
            ProductInternalApi productInternalApi) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.productInternalApi = productInternalApi;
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
