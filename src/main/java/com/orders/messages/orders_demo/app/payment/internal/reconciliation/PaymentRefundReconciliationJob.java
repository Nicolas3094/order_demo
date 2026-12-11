package com.orders.messages.orders_demo.app.payment.internal.reconciliation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.hibernate.Hibernate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRecoveryService;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundRepository;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundTransitionService;

/** Entry point reserved for the refund reconciliation behavior defined by its integration tests. */
@Component
public class PaymentRefundReconciliationJob {
    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundReconciliationJob.class);

    private final Clock clock;
    private final Duration processingTimeout;
    /** Reads payment data in a short, separate transaction. */
    private final TransactionTemplate readTransaction;
    /** Saves payment, order and stock changes in a separate transaction. */
    private final TransactionTemplate outcomeTransaction;
    private final int batchSize;
    private final RefundProviderGatewayResolver refundProviderGatewayResolver;
    private final PaymentRefundRepository paymentRefundRepository;
    private final PaymentRefundRecoveryService paymentRefundRecoveryService;
    private final PaymentRefundTransitionService paymentRefundTransitionService;

    public PaymentRefundReconciliationJob(
            Clock clock,
            @Value("${payments.refund-reconciliation.processing-timeout:PT15M}") Duration processingTimeout,
            @Value("${payments.refund-reconciliation.batch-size:2}") int batchSize,
            PlatformTransactionManager transactionManager,
            PaymentRefundRepository paymentRefundRepository,
            PaymentRefundRecoveryService paymentRefundRecoveryService,
            PaymentRefundTransitionService paymentRefundTransitionService,
            RefundProviderGatewayResolver refundProviderGatewayResolver) {

        if (processingTimeout.isNegative() || processingTimeout.isZero()) {
            throw new IllegalArgumentException("Payment processing timeout must be positive.");
        }

        if (batchSize < 1) {
            throw new IllegalArgumentException("Payment reconciliation batch size must be positive.");
        }

        this.clock = clock;
        this.processingTimeout = processingTimeout;
        this.batchSize = batchSize;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outcomeTransaction = new TransactionTemplate(transactionManager);
        this.outcomeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.refundProviderGatewayResolver = refundProviderGatewayResolver;
        this.paymentRefundRepository = paymentRefundRepository;
        this.paymentRefundRecoveryService = paymentRefundRecoveryService;
        this.paymentRefundTransitionService = paymentRefundTransitionService;
    }

    @Scheduled(fixedDelayString = "${payments.refund-reconciliation.fixed-delay:60000}", initialDelayString = "${payments.refund-reconciliation.initial-delay:3600000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void reconcileRefunds() {

        Instant deadline = clock.instant().minus(processingTimeout);

        UUID cursor = null;
        List<UUID> pendingRefunds;

        do {
            pendingRefunds = paymentRefundRepository.findPendingRefundIdsBeforeDeadline(
                    deadline, cursor, PageRequest.of(0, batchSize));

            for (UUID pendingRefund : pendingRefunds) {
                try {
                    reconcileRefund(pendingRefund, deadline);
                } catch (RuntimeException reconciliationFailure) {
                    LOGGER.warn("Could not reconcile payment {}; it will be reconsidered on the next run.",
                            pendingRefund, reconciliationFailure);
                }
            }

            if (!pendingRefunds.isEmpty()) {
                cursor = pendingRefunds.getLast();
            }

        } while (!pendingRefunds.isEmpty());
    }

    private void reconcileRefund(UUID refundId, Instant deadline) {

        var paymentRefundSnapshot = readTransaction
                .execute(status -> {

                    var persistedRefund = paymentRefundRepository.findById(refundId).orElse(null);

                    if (persistedRefund != null) {
                        Hibernate.initialize(persistedRefund.getPaymentAttempt());
                    }

                    return persistedRefund;
                });

        boolean hasInvalidState = paymentRefundSnapshot == null
                || (paymentRefundSnapshot.getStatus() != RefundStatus.PENDING
                        && paymentRefundSnapshot.getStatus() != RefundStatus.REQUIRES_ACTION
                        && paymentRefundSnapshot.getStatus() != RefundStatus.CREATED);
        boolean isExpired = paymentRefundSnapshot != null && paymentRefundSnapshot.getUpdatedAt().isAfter(deadline);

        if (hasInvalidState || isExpired) {
            LOGGER.warn("Payment refund snapshot is null, has invalid status or is expired.");
            return;
        }

        RefundProviderGateway gateway = refundProviderGatewayResolver.resolve(paymentRefundSnapshot.getProvider());

        boolean hasProviderRefundId = StringUtils.hasText(paymentRefundSnapshot.getProviderRefundId());

        RefundProviderResult providerResult;

        if (!hasProviderRefundId) {

            UUID orderId = paymentRefundSnapshot.getPaymentAttempt().getOrderId();
            UUID paymentAttemptId = paymentRefundSnapshot.getPaymentAttempt().getId();

            var refundProviderResult = recoverReferenceAndTryAgain(orderId, paymentAttemptId, refundId);

            if (refundProviderResult.isEmpty()) {
                return;
            }

            providerResult = refundProviderResult.get();

        } else {
            providerResult = gateway.lookupRefund(
                    new RefundProviderLookup(
                            paymentRefundSnapshot.getProvider(),
                            paymentRefundSnapshot.getProviderRefundId(),
                            paymentRefundSnapshot.getProviderPaymentRef(),
                            paymentRefundSnapshot.getAmount(),
                            paymentRefundSnapshot.getCurrency()));
        }

        if (!hasConfirmedResult(providerResult)) {
            return;
        }

        outcomeTransaction.executeWithoutResult(status -> {
            var persistedRefund = paymentRefundRepository.findById(refundId).orElse(null);

            if (persistedRefund == null || (RefundStatus.PENDING != persistedRefund.getStatus()
                    && RefundStatus.CREATED != persistedRefund.getStatus()
                    && RefundStatus.REQUIRES_ACTION != persistedRefund.getStatus())) {
                return;
            }

            switch (providerResult.status()) {
                case CREATED -> {
                }
                case PENDING, REQUIRES_ACTION, FAILED, CANCELLED, SUCCEEDED ->
                    paymentRefundTransitionService.transitionRefundState(providerResult, refundId);
                default -> {
                    throw new IllegalStateException(
                            "Provider refund status '" + providerResult.status() + "'  is not terminal.");
                }
            }
        });
    }

    private Optional<RefundProviderResult> recoverReferenceAndTryAgain(UUID orderId, UUID paymentId, UUID refundId) {

        var recoveredRefund = paymentRefundRecoveryService.recoverRefund(orderId, paymentId, refundId);

        if (recoveredRefund.isEmpty()) {
            LOGGER.warn(
                    "Refund for payment {} cannot be recovered automatically; provider confirmation is required.",
                    paymentId);
            return Optional.empty();
        }
        var paymentSnapshot = readTransaction
                .execute(status -> paymentRefundRepository.findById(refundId)).orElse(null);

        if (paymentSnapshot == null) {
            return Optional.empty();
        }
        return switch (paymentSnapshot.getStatus()) {
            case PENDING, CREATED, REQUIRES_ACTION -> recoveredRefund;
            default -> Optional.empty();
        };

    }

    private boolean hasConfirmedResult(RefundProviderResult providerResult) {
        if (providerResult == null || providerResult.status() == null) {
            return false;
        }
        return switch (providerResult.status()) {
            case SUCCEEDED ->
                providerResult.providerPaymentRef() != null && !providerResult.providerPaymentRef().isBlank()
                        && providerResult.providerPaymentRef().length() <= 100;
            case FAILED -> providerResult.failureReason() != null
                    && providerResult.failureReason() != null && !providerResult.failureReason().isBlank()
                    && providerResult.failureReason().length() <= 500;
            case PENDING, REQUIRES_ACTION ->
                StringUtils.hasText(providerResult.providerRefundId());
            case CANCELLED -> true;
            default -> false;
        };
    }
}
