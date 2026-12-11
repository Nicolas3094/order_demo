package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.util.UUID;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeRefundService;
import com.stripe.exception.StripeException;

/**
 * Coordinates full refunds using short database transactions.
 * Local preparation commits before Stripe is called. Provider results are saved
 * in a separate transaction, and retries reuse the same local refund ID.
 */
@Service
public class PaymentRefundService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundService.class);

    private final StripeRefundService stripeRefundService;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentRefundRepository paymentRefundRepository;
    private final TransactionTemplate transactionTemplate;

    /** Creates the coordinator with its provider, repositories and transaction template. */
    public PaymentRefundService(StripeRefundService stripeRefundService,
            PaymentAttemptRepository paymentAttemptRepository,
            PaymentRefundRepository paymentRefundRepository,
            TransactionTemplate transactionTemplate) {
        this.stripeRefundService = stripeRefundService;
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentRefundRepository = paymentRefundRepository;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Creates or reuses a refund for a succeeded Stripe payment.
     * Only refunds in {@code CREATED} are submitted to Stripe. Other states return
     * their stored result without another provider request.
     *
     * @param orderId   order associated with the payment
     * @param paymentId original payment to refund
     * @return the stored refund details after preparation or provider confirmation
     * @throws PaymentNotFoundException     if the payment is missing or belongs to another order
     * @throws InvalidPaymentStateException if the payment cannot be refunded
     * @throws PaymentProviderException     if the Stripe request fails; the local refund
     *                                      remains available for a retry, since the remote result may be unknown
     * @throws IllegalStateException        if called within an active database transaction
     */
    public PaymentRefundResponse initializeRefund(UUID orderId, UUID paymentId) {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund coordination must run outside a database transaction.");
        }

        LOGGER.info("Initializing refund for order {} and payment {}.", orderId, paymentId);
        var validatedRefund = recoverOrCreateRefundPayment(orderId, paymentId);
        LOGGER.info("Refund {} is ready for payment {} with status {}.",
                validatedRefund.getId(), paymentId, validatedRefund.getStatus());

        return switch (validatedRefund.getStatus()) {
            case CREATED -> handleWithStripe(validatedRefund);
            default -> {
                LOGGER.info("Returning stored refund {} with status {} without another provider request.",
                        validatedRefund.getId(), validatedRefund.getStatus());
                yield PaymentRefundMapper.toResponse(validatedRefund);
            }
        };
    }

    /**
     * Calls Stripe outside a database transaction using the local refund ID as the
     * idempotency key, then saves the returned reference and status.
     * An unsupported provider status is rejected without marking the refund as failed.
     */
    private PaymentRefundResponse handleWithStripe(PaymentRefundEntity validatedRefund) {

        if (PaymentProvider.STRIPE != validatedRefund.getProvider()) {
            throw new InvalidPaymentStateException("Refund is not handled by Stripe.");
        }

        try {
            LOGGER.info("Requesting Stripe refund for local refund {}.", validatedRefund.getId());
            var response = stripeRefundService.createRefund(
                    validatedRefund.getId(),
                    validatedRefund.getProviderPaymentRef());

            var refundStatus = RefundStatus.getFromName(response.getStatus());
            LOGGER.info("Stripe returned status {} for refund {}.", refundStatus, validatedRefund.getId());

            if (!StringUtils.hasText(response.getId())) {
                throw new InvalidPaymentStateException("Provider refund ID is empty.");
            }

            return switch (refundStatus) {
                case PENDING -> changeRefundStatus(
                        validatedRefund.getId(),
                        response.getId(),
                        refundStatus,
                        (payment) -> payment.markAsPending(response.getId()));

                case SUCCEEDED -> changeRefundStatus(
                        validatedRefund.getId(),
                        response.getId(),
                        refundStatus,
                        (payment) -> payment.markAsSucceeded(response.getId()));

                case FAILED -> changeRefundStatus(
                        validatedRefund.getId(),
                        response.getId(),
                        refundStatus,
                        (payment) -> payment.markAsFailed(response.getId(), response.getFailureReason()));

                case REQUIRES_ACTION -> changeRefundStatus(
                        validatedRefund.getId(),
                        response.getId(),
                        refundStatus,
                        (payment) -> payment.markAsRequiresAction(response.getId()));

                case CANCELLED -> changeRefundStatus(
                        validatedRefund.getId(),
                        response.getId(),
                        refundStatus,
                        (payment) -> payment.markAsCancelled(response.getId()));

                default -> throw new IllegalStateException("Unknown Stripe refund status.");
            };

        } catch (StripeException e) {
            LOGGER.warn("Stripe refund request failed for refund {}; the provider outcome may be unknown. "
                    + "HTTP status={}, code={}, requestId={}.",
                    validatedRefund.getId(), e.getStatusCode(), e.getCode(), e.getRequestId());
            throw new PaymentProviderException("Refunding error with Stripe.", e);
        }
    }

    /**
     * Locks the current refund, applies the provider result and maps the response
     * within one transaction. The lock is released when the transaction ends.
     */
    private PaymentRefundResponse changeRefundStatus(
            UUID refundId,
            String stripeRefundId,
            RefundStatus stripeStatus,
            Consumer<PaymentRefundEntity> consumer) {
        return transactionTemplate.execute(
                status -> {
                    var persistedRefund = paymentRefundRepository.findByIdForUpdate(refundId)
                            .orElseThrow(PaymentRefundNotFoundException::new);

                    if (RefundStatus.SUCCEEDED == persistedRefund.getStatus()
                            && (RefundStatus.PENDING == stripeStatus
                                    || RefundStatus.REQUIRES_ACTION == stripeStatus)) {

                        if (!stripeRefundId.equals(persistedRefund.getProviderRefundId())) {
                            throw new InvalidPaymentStateException("Invalid provider refund ID.");
                        }

                        LOGGER.debug("Ignoring delayed status {} for succeeded refund {}.", stripeStatus, refundId);
                        return PaymentRefundMapper.toResponse(persistedRefund);
                    }

                    LOGGER.debug("Applying provider status {} to refund {} with current status {}.",
                            stripeStatus, refundId, persistedRefund.getStatus());
                    consumer.accept(persistedRefund);

                    return PaymentRefundMapper.toResponse(paymentRefundRepository.save(persistedRefund));
                });
    }

    /**
     * Locks and validates the original payment before finding or creating its refund.
     * Requests for the same payment wait for this transaction to finish, so they reuse
     * the same refund. The payment's key identifies the local refund; the refund ID
     * identifies the request sent to Stripe.
     */
    private PaymentRefundEntity recoverOrCreateRefundPayment(UUID orderId, UUID paymentId) {
        return transactionTemplate.execute(event -> {

            PaymentAttemptEntity paymentAttempt = paymentAttemptRepository.findByIdForUpdate(paymentId)
                    .orElseThrow(PaymentNotFoundException::new);

            if (PaymentStatus.SUCCEEDED != paymentAttempt.getStatus()) {
                throw new InvalidPaymentStateException("Only succeeded payments can be refunded.");
            }

            if (PaymentProvider.STRIPE != paymentAttempt.getProvider()) {
                throw new InvalidPaymentStateException("Refund is currently supported only for STRIPE.");
            }

            if (!orderId.equals(paymentAttempt.getOrderId())) {
                throw new PaymentNotFoundException();
            }

            if (!StringUtils.hasText(paymentAttempt.getIdempotencyKey())) {
                throw new InvalidPaymentStateException("Payment must have idempotency key.");
            }

            var paymentRefund = paymentRefundRepository.findByIdempotencyKey(paymentAttempt.getIdempotencyKey());

            if (paymentRefund.isPresent()) {
                var existentRefund = paymentRefund.get();

                if (!existentRefund.getPaymentAttempt().getId().equals(paymentAttempt.getId())) {
                    throw new InvalidPaymentStateException("Refunded payment must come from the requested payment.");
                }

                LOGGER.debug("Reusing refund {} for payment {}.", existentRefund.getId(), paymentId);
                return existentRefund;
            }

            var newRefund = PaymentRefundEntity.builder()
                    .paymentAttempt(paymentAttempt)
                    .idempotencyKey(paymentAttempt.getIdempotencyKey())
                    .build();

            LOGGER.debug("Preparing a new local refund for payment {}.", paymentId);
            return paymentRefundRepository.save(newRefund);
        });
    }

    @Transactional
    public PaymentRefundEntity recoverRefundPayment(UUID orderId, UUID paymentId, UUID refundId) {

        LOGGER.debug("Checking refund {} for recovery, order {} and payment {}.", refundId, orderId, paymentId);
        var refund = paymentRefundRepository.findByIdForUpdate(refundId)
                .orElseThrow(PaymentRefundNotFoundException::new);

        var refundPaymentAttempt = refund.getPaymentAttempt();

        if (!refundPaymentAttempt.getId().equals(paymentId)) {
            throw new PaymentNotFoundException("Payment ID does not match with persisted refund.");
        }

        if (!orderId.equals(refundPaymentAttempt.getOrderId())) {
            throw new PaymentNotFoundException("Order Id is different from persisted payment.");
        }

        if (RefundStatus.SUCCEEDED == refund.getStatus()
                || RefundStatus.FAILED == refund.getStatus()
                || RefundStatus.CANCELLED == refund.getStatus()) {
            throw new InvalidPaymentStateException("Only 'open' refunds can be recovered.");
        }

        if (refund.getProviderRefundId() != null) {
            throw new InvalidPaymentStateException("Refund has already a provider refund ID.");
        }

        if (PaymentStatus.SUCCEEDED != refundPaymentAttempt.getStatus()) {
            throw new InvalidPaymentStateException("Only succeeded payments can be refunded.");
        }

        if (!StringUtils.hasText(refundPaymentAttempt.getIdempotencyKey())) {
            throw new InvalidPaymentStateException("Payment must have idempotency key.");
        }

        LOGGER.debug("Refund {} is eligible for provider reference recovery with status {}.",
                refundId, refund.getStatus());
        return refund;
    }

}
