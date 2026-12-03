package com.orders.messages.orders_demo.app.payment.internal.transition;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptMapper;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;

import jakarta.persistence.OptimisticLockException;

@Service
public class PaymentAttemptTransitionService {
    private static final Duration PAYMENT_LIFETIME = Duration.ofMinutes(15);

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final CustomerInternalApi customerInternalApi;
    private final ProductInternalApi productInternalApi;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public PaymentAttemptTransitionService(PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi,
            CustomerInternalApi customerInternalApi,
            ProductInternalApi productInternalApi,
            TransactionTemplate transactionTemplate,
            Clock clock) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.customerInternalApi = customerInternalApi;
        this.productInternalApi = productInternalApi;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * Moves a {@link PaymentStatus#CREATED} attempt to {@link PaymentStatus#PROCESSING} within a transaction.
     * Rejects an attempt at or beyond its 15-minute deadline, validates the order and
     * customer, and delegates the state transition to the entity. No provider is contacted.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt to start
     * @return the updated payment response
     * @throws PaymentNotFoundException     if the attempt is missing or belongs to another order
     * @throws InvalidPaymentStateException if the attempt is expired, is not {@link PaymentStatus#CREATED}, or the
     *                                      customer is blocked
     * @throws InvalidOrderStateException   if the order cannot receive payment
     */
    @Transactional
    public PaymentAttemptResponse startProcessing(UUID orderId, UUID paymentId) {
        PaymentAttemptEntity paymentAttempt = findPaymentAttempt(orderId, paymentId);

        if (paymentAttempt.getStatus() == PaymentStatus.CREATED
                && hasReachedPaymentDeadline(paymentAttempt, clock.instant())) {
            throw new InvalidPaymentStateException("Expired payment attempts cannot start processing.");
        }

        orderInternalApi.validateCanReceivePayment(orderId);
        UUID customerId = orderInternalApi.getOrderById(orderId).customerId();
        validateCustomerCanStartPayment(customerId);

        paymentAttempt.startProcessing();

        return PaymentAttemptMapper.toResponse(paymentAttemptRepository.save(paymentAttempt));
    }

    /**
     * Records success and marks the associated order as paid in one transaction.
     * An identical notification for an already successful attempt returns its existing
     * response. A different reference, an invalid state, or a reference used by another
     * attempt with the same provider is rejected.
     *
     * <p>
     * Concurrent matching notifications may be recognized after rollback by
     * {@link #executePaymentNotification} without applying order changes again.
     * </p>
     *
     * @param orderId     expected owner order
     * @param paymentId   attempt receiving the success notification
     * @param providerRef reference identifying the successful payment at the provider
     * @return the successful attempt's response
     * @throws PaymentNotFoundException     if the attempt is missing or belongs to another order
     * @throws InvalidPaymentStateException if the state or provider reference conflicts with success
     * @throws InvalidOrderStateException   if the order cannot be marked as paid
     */
    public PaymentAttemptResponse markAsSucceeded(UUID orderId, UUID paymentId, String providerRef) {
        return executePaymentNotification(orderId, paymentId,
                () -> markAsSucceededInTransaction(orderId, paymentId, providerRef),
                payment -> payment.getStatus() == PaymentStatus.SUCCEEDED
                        && Objects.equals(providerRef, payment.getProviderRef()));
    }

    /**
     * Records failure, restores reserved stock, and returns the order to
     * {@code PENDING_PAYMENT} in one transaction. An identical failure notification
     * returns the existing result; different recorded failure details are rejected.
     *
     * <p>
     * Matching concurrent results may be recovered after rollback without restoring
     * stock or changing the order a second time.
     * </p>
     *
     * @param orderId      expected owner order
     * @param paymentId    attempt receiving the failure notification
     * @param code         provider failure code
     * @param errorMessage provider failure description
     * @return the failed attempt's response
     * @throws PaymentNotFoundException     if the attempt is missing or belongs to another order
     * @throws InvalidPaymentStateException if the payment state or recorded failure details conflict
     * @throws InvalidOrderStateException   if the order cannot return to pending payment
     */
    public PaymentAttemptResponse markAsFailed(UUID orderId, UUID paymentId, Integer code, String errorMessage) {
        return executePaymentNotification(orderId, paymentId,
                () -> markAsFailedInTransaction(orderId, paymentId, code, errorMessage),
                payment -> payment.getStatus() == PaymentStatus.FAILED
                        && Objects.equals(code, payment.getFailureCode())
                        && Objects.equals(errorMessage, payment.getFailureMessage()));
    }

    /**
     * Cancels a CREATED or PROCESSING attempt locally, restores stock, and returns
     * the order to {@code PENDING_PAYMENT} in one transaction. No provider is contacted;
     * this operation does not confirm cancellation of an external charge.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt to cancel
     * @return the cancelled payment response
     * @throws PaymentNotFoundException     if the attempt is missing or belongs to another order
     * @throws InvalidPaymentStateException if the attempt is not CREATED or PROCESSING
     * @throws InvalidOrderStateException   if the order cannot return to pending payment
     */
    @Transactional
    public PaymentAttemptResponse markAsCancelled(UUID orderId, UUID paymentId) {
        PaymentAttemptEntity paymentAttempt = findPaymentAttempt(orderId, paymentId);

        if (PaymentStatus.CANCELLED == paymentAttempt.getStatus()) {
            return PaymentAttemptMapper.toResponse(paymentAttempt);
        }

        paymentAttempt.cancel();

        increaseStock(orderId);

        orderInternalApi.markAsPending(orderId);

        return PaymentAttemptMapper.toResponse(paymentAttemptRepository.save(paymentAttempt));
    }

    /**
     * Applies success inside the transaction provided by the notification coordinator.
     * Returns an identical recorded success immediately; otherwise checks reference reuse,
     * transitions the attempt, marks the order as paid, and saves the attempt.
     *
     * @param orderId     expected owner order
     * @param paymentId   attempt to complete
     * @param providerRef provider reference to record
     * @return the existing or newly applied success response
     * @throws PaymentNotFoundException     if the attempt is missing or belongs to another order
     * @throws InvalidPaymentStateException if the reference or payment state conflicts
     * @throws InvalidOrderStateException   if the order cannot be marked as paid
     */
    private PaymentAttemptResponse markAsSucceededInTransaction(UUID orderId, UUID paymentId, String providerRef) {
        PaymentAttemptEntity payment = findPaymentAttempt(orderId, paymentId);

        if (PaymentStatus.SUCCEEDED == payment.getStatus()) {

            if (providerRef.equals(payment.getProviderRef())) {
                return PaymentAttemptMapper.toResponse(payment);
            }

            throw new InvalidPaymentStateException("Successful payment has a different provider reference.");
        }

        if (paymentAttemptRepository.existsByProviderAndProviderRef(payment.getProvider(), providerRef)) {
            throw new InvalidPaymentStateException("A successful payment has the same provider reference.");
        }

        payment.markAsSucceeded(providerRef);

        orderInternalApi.markAsPaid(orderId);

        return PaymentAttemptMapper.toResponse(paymentAttemptRepository.save(payment));
    }

    /**
     * Applies failure within the notification coordinator's transaction.
     * Returns an identical recorded failure immediately. For a new failure, transitions
     * the attempt, returns the order to pending payment, restores stock, and saves.
     * Any exception propagates so all effects can be rolled back together.
     *
     * @param orderId      expected owner order
     * @param paymentId    attempt to fail
     * @param code         provider failure code
     * @param errorMessage provider failure description
     * @return the existing or newly applied failure response
     * @throws PaymentNotFoundException     if the attempt is missing or belongs to another order
     * @throws InvalidPaymentStateException if the state or recorded details conflict
     * @throws InvalidOrderStateException   if the order cannot return to pending payment
     */
    private PaymentAttemptResponse markAsFailedInTransaction(UUID orderId, UUID paymentId, Integer code,
            String errorMessage) {
        PaymentAttemptEntity payment = findPaymentAttempt(orderId, paymentId);

        if (PaymentStatus.FAILED.equals(payment.getStatus())) {

            if (!code.equals(payment.getFailureCode()) || !errorMessage.equals(payment.getFailureMessage())) {
                throw new InvalidPaymentStateException("Failed payment has different failure details.");
            }

            return PaymentAttemptMapper.toResponse(payment);
        }

        payment.markAsFailed(code, errorMessage);

        orderInternalApi.markAsPending(orderId);

        increaseStock(orderId);

        return PaymentAttemptMapper.toResponse(paymentAttemptRepository.save(payment));
    }

    /**
     * Executes a notification within the template's transaction.
     * After a recoverable failure and completed rollback, reads the attempt again and
     * returns it only if its order and recorded outcome match the notification.
     * Otherwise rethrows the original failure.
     *
     * <p>
     * Recovery is skipped while a caller-owned transaction remains active.
     * The recovery lookup never executes the notification again.
     * </p>
     *
     * @param orderId             expected owner order
     * @param paymentId           attempt receiving the notification
     * @param notification        operation that changes payment, order, and stock as needed
     * @param matchesNotification predicate recognizing an already applied equivalent outcome
     * @return the operation result or a matching committed result from another request
     * @throws RuntimeException if the operation fails and no equivalent result can be recovered
     */
    private PaymentAttemptResponse executePaymentNotification(UUID orderId, UUID paymentId,
            Supplier<PaymentAttemptResponse> notification, Predicate<PaymentAttemptEntity> matchesNotification) {
        try {
            return transactionTemplate.execute(status -> notification.get());

        } catch (RuntimeException notificationFailure) {
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    || !canRecoverPaymentNotification(notificationFailure)) {
                throw notificationFailure;
            }

            // Re-read only after rollback. Recognizing the result must not repeat order or
            // stock changes.
            return transactionTemplate.execute(status -> paymentAttemptRepository.findById(paymentId)
                    .filter(payment -> orderId.equals(payment.getOrderId()))
                    .filter(matchesNotification)
                    .map(PaymentAttemptMapper::toResponse)
                    .orElseThrow(() -> notificationFailure));
        }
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
     * Identifies conflicts that allow checking for an already applied notification.
     * Accepts optimistic locking failures and invalid payment or order states, excluding
     * missing payments and missing orders. Does not inspect or modify persisted data.
     *
     * @param notificationFailure failure from notification execution or transaction completion
     * @return true if a post-rollback lookup may recognize an equivalent committed outcome
     */
    private boolean canRecoverPaymentNotification(RuntimeException notificationFailure) {
        return notificationFailure instanceof OptimisticLockingFailureException
                || notificationFailure instanceof OptimisticLockException
                || (notificationFailure instanceof InvalidPaymentStateException
                        && !(notificationFailure instanceof PaymentNotFoundException))
                || (notificationFailure instanceof InvalidOrderStateException
                        && !(notificationFailure instanceof OrderNotFoundException));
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
     * Loads the customer and rejects a blocked account independently of order state.
     * Does not validate resource ownership or email verification.
     *
     * @param customerId customer associated with the order
     * @throws InvalidPaymentStateException if the customer is blocked
     */
    private void validateCustomerCanStartPayment(UUID customerId) {
        CustomerResponse customer = customerInternalApi.getCustomer(customerId);

        if (CustomerStatus.BLOCKED.equals(customer.status())) {
            throw new InvalidPaymentStateException("Blocked customers cannot start payments.");
        }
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
