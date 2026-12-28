package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderRequest;

import jakarta.persistence.EntityManager;

/**
 * Coordinates full refunds using short database transactions.
 * Prepares the local refund before calling the selected provider outside a database
 * transaction. The transition service validates and saves the provider result in a
 * separate transaction. Retries reuse the same local refund ID.
 */
@Service
public class PaymentRefundService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundService.class);

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentRefundRepository paymentRefundRepository;
    private final TransactionTemplate transactionTemplate;
    private final EntityManager entityManager;
    private final RefundProviderGatewayResolver refundProviderGatewayResolver;
    private final PaymentRefundTransitionService paymentRefundTransitionService;

    /** Creates the coordinator with repositories, transaction support, gateway resolver and transition service. */
    public PaymentRefundService(
            PaymentAttemptRepository paymentAttemptRepository,
            PaymentRefundRepository paymentRefundRepository,
            TransactionTemplate transactionTemplate,
            EntityManager entityManager,
            RefundProviderGatewayResolver refundProviderGatewayResolver,
            PaymentRefundTransitionService paymentRefundTransitionService) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentRefundRepository = paymentRefundRepository;
        this.transactionTemplate = transactionTemplate;
        this.entityManager = entityManager;
        this.refundProviderGatewayResolver = refundProviderGatewayResolver;
        this.paymentRefundTransitionService = paymentRefundTransitionService;
    }

    /**
     * Creates or reuses a refund for a succeeded payment.
     * Only refunds in {@code CREATED} need a provider gateway. Other states return
     * their stored details without resolving or calling a gateway.
     * The prepared refund is detached so a later transaction reads any webhook updates.
     * Provider calls run after local preparation commits. The transition service
     * saves the result, or returns the current success when the result is delayed.
     *
     * @param orderId   order associated with the payment
     * @param paymentId original payment to refund
     * @return the stored refund details after preparation or provider confirmation
     * @throws PaymentNotFoundException     if the payment is missing or belongs to another order
     * @throws InvalidPaymentStateException if the payment cannot be refunded
     * @throws PaymentProviderException     if the provider request fails; the local refund
     *                                      remains stored because the remote outcome may be unknown
     * @throws IllegalStateException        if called within an active database transaction
     */
    public PaymentRefundResponse initializeRefund(UUID orderId, UUID paymentId) {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund coordination must run outside a database transaction.");
        }

        LOGGER.info("Initializing refund for order {} and payment {}.", orderId, paymentId);
        var persistedPaymentRefund = recoverOrCreateRefundPayment(orderId, paymentId);
        entityManager.detach(persistedPaymentRefund);
        LOGGER.debug("Local refund {} is available for payment {}; provider={}, status={}.",
                persistedPaymentRefund.getId(), paymentId,
                persistedPaymentRefund.getProvider(), persistedPaymentRefund.getStatus());

        return switch (persistedPaymentRefund.getStatus()) {
            case CREATED -> handleCreatedRefund(persistedPaymentRefund);
            default -> {
                LOGGER.info("Returning stored refund {} with status {} without another provider request.",
                        persistedPaymentRefund.getId(), persistedPaymentRefund.getStatus());
                yield PaymentRefundMapper.toResponse(persistedPaymentRefund);
            }
        };
    }

    /**
     * Selects the provider gateway and requests a full refund outside a database transaction.
     * Passes the normalized result to the transition service, which owns validation,
     * state changes and the transaction used to save them.
     *
     * @param persistedPaymentRefund committed local refund in CREATED state
     * @return the current refund details after processing the provider result
     */
    private PaymentRefundResponse handleCreatedRefund(PaymentRefundEntity persistedPaymentRefund) {

        RefundProviderGateway gateway = refundProviderGatewayResolver.resolve(persistedPaymentRefund.getProvider());

        LOGGER.info("Requesting refund {} from provider {}.",
                persistedPaymentRefund.getId(), persistedPaymentRefund.getProvider());
        var providerResult = gateway
                .createRefund(
                        new RefundProviderRequest(
                                persistedPaymentRefund.getId(),
                                persistedPaymentRefund.getProviderPaymentRef(),
                                persistedPaymentRefund.getReason()));

        LOGGER.debug("Received provider result for refund {}; delegating validation and state update.",
                persistedPaymentRefund.getId());
        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(
                providerResult, persistedPaymentRefund.getId());
        LOGGER.info("Refund {} now has local status {} after processing the provider result.",
                paymentRefundResponse.id(), paymentRefundResponse.status());
        return paymentRefundResponse;

    }

    /**
     * Locks and validates the original payment before finding or creating its refund.
     * Requests for the same payment wait for this transaction to finish, so they reuse
     * the same refund. The payment's key identifies the local refund; the refund ID
     * identifies the idempotent request sent to the provider.
     * This transaction does not call the provider.
     *
     * @param orderId order associated with the original payment
     * @param paymentId succeeded payment to refund
     * @return the existing refund or a newly stored refund in CREATED state
     */
    private PaymentRefundEntity recoverOrCreateRefundPayment(UUID orderId, UUID paymentId) {
        return transactionTemplate.execute(event -> {

            PaymentAttemptEntity paymentAttempt = paymentAttemptRepository.findByIdForUpdate(paymentId)
                    .orElseThrow(PaymentNotFoundException::new);

            if (PaymentStatus.SUCCEEDED != paymentAttempt.getStatus()) {
                throw new InvalidPaymentStateException("Only succeeded payments can be refunded.");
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

    /**
     * Locks an existing refund and checks whether its missing provider reference can be recovered.
     * Checks its payment and order, rejects terminal states and known provider references,
     * and requires a succeeded payment with an idempotency key.
     * Does not create a refund, call a provider or change the stored state.
     * The caller checks the recovery window after this transaction finishes.
     *
     * @param orderId expected order for the original payment
     * @param paymentId expected original payment
     * @param refundId local refund to read and validate
     * @return the validated refund with no provider refund reference
     * @throws PaymentRefundNotFoundException if the refund does not exist
     * @throws PaymentNotFoundException if the payment or order does not match
     * @throws InvalidPaymentStateException if the refund or payment cannot be recovered
     */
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
