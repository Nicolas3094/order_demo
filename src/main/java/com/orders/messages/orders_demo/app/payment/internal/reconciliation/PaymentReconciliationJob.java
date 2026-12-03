package com.orders.messages.orders_demo.app.payment.internal.reconciliation;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderResult;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

@Component
public class PaymentReconciliationJob {
    private static final Logger logger = LoggerFactory.getLogger(PaymentReconciliationJob.class);

    private final PaymentAttemptRepository paymentRepository;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;
    private final ObjectProvider<PaymentProviderGateway> providerGateway;
    private final Clock clock;
    private final Duration processingTimeout;
    private final int batchSize;
    private final TransactionTemplate readTransaction;
    private final TransactionTemplate outcomeTransaction;

    public PaymentReconciliationJob(PaymentAttemptRepository paymentRepository,
            PaymentAttemptTransitionService paymentAttemptTransitionService,
            ObjectProvider<PaymentProviderGateway> providerGateway,
            PlatformTransactionManager transactionManager,
            Clock clock,
            @Value("${payments.reconciliation.processing-timeout:PT15M}") Duration processingTimeout,
            @Value("${payments.reconciliation.batch-size:100}") int batchSize) {
        if (processingTimeout.isNegative() || processingTimeout.isZero()) {
            throw new IllegalArgumentException("Payment processing timeout must be positive.");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("Payment reconciliation batch size must be positive.");
        }
        this.paymentRepository = paymentRepository;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
        this.providerGateway = providerGateway;
        this.clock = clock;
        this.processingTimeout = processingTimeout;
        this.batchSize = batchSize;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outcomeTransaction = new TransactionTemplate(transactionManager);
        this.outcomeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(fixedDelayString = "${payments.reconciliation.fixed-delay:60000}", initialDelayString = "${payments.reconciliation.initial-delay:60000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void reconcileProcessingPayments() {

        PaymentProviderGateway gateway = providerGateway.getIfAvailable();

        if (gateway == null) {
            logger.debug("Payment reconciliation skipped: no provider gateway is configured.");
            return;
        }

        Instant deadline = clock.instant().minus(processingTimeout);
        UUID pointerId = null;
        List<UUID> outdatedPaymentsList;

        do {
            outdatedPaymentsList = paymentRepository.findProcessingPaymentIdsDueForReconciliation(
                    PaymentStatus.PROCESSING,
                    deadline,
                    pointerId,
                    PageRequest.of(0, batchSize));

            for (UUID outDatedPaymentId : outdatedPaymentsList) {
                try {
                    reconcilePayment(outDatedPaymentId, deadline, gateway);
                } catch (RuntimeException reconciliationFailure) {
                    logger.warn("Could not reconcile payment {}; it will be reconsidered on the next run.",
                            outDatedPaymentId, reconciliationFailure);
                }
            }

            if (!outdatedPaymentsList.isEmpty()) {
                pointerId = outdatedPaymentsList.getLast();
            }
        } while (!outdatedPaymentsList.isEmpty());
    }

    private void reconcilePayment(UUID paymentId, Instant deadline, PaymentProviderGateway gateway) {
        PaymentAttemptEntity paymentSnapshot = readTransaction
                .execute(status -> paymentRepository.findById(paymentId).orElse(null));

        if (paymentSnapshot == null || paymentSnapshot.getStatus() != PaymentStatus.PROCESSING
                || paymentSnapshot.getUpdatedAt().isAfter(deadline)) {
            return;
        }
        var paymentLookup = new PaymentProviderLookup(
                paymentSnapshot.getProvider(),
                paymentSnapshot.getProviderCheckoutId(),
                paymentSnapshot.getProviderRef(),
                paymentSnapshot.getAmount(),
                paymentSnapshot.getCurrency());
        // The provider call runs after the read transaction has finished, without holding database locks.
        PaymentProviderResult providerResult = gateway.lookupPayment(paymentLookup);

        if (!hasConfirmedOutcome(providerResult)) {
            return;
        }

        outcomeTransaction.executeWithoutResult(status -> {
            var currentPayment = paymentRepository.findById(paymentId).orElse(null);

            if (currentPayment == null || currentPayment.getStatus() != PaymentStatus.PROCESSING) {
                return;
            }

            // Re-read after the remote lookup; @Version also protects changes that race with this transaction.
            switch (providerResult.outcome()) {
                case SUCCEEDED ->
                    paymentAttemptTransitionService.markAsSucceeded(
                            currentPayment.getOrderId(), paymentId, providerResult.providerRef());
                case FAILED -> paymentAttemptTransitionService.markAsFailed(
                        currentPayment.getOrderId(),
                        paymentId,
                        providerResult.failureCode(),
                        providerResult.failureMessage());
                case CANCELLED ->
                    paymentAttemptTransitionService.markAsCancelled(currentPayment.getOrderId(), paymentId);
                default -> throw new IllegalStateException("Provider outcome is not terminal.");
            }
        });
    }

    private boolean hasConfirmedOutcome(PaymentProviderResult providerResult) {
        if (providerResult == null || providerResult.outcome() == null) {
            return false;
        }
        return switch (providerResult.outcome()) {
            case SUCCEEDED -> providerResult.providerRef() != null && !providerResult.providerRef().isBlank()
                    && providerResult.providerRef().length() <= 100;
            case FAILED -> providerResult.failureCode() != null
                    && providerResult.failureCode() >= 400 && providerResult.failureCode() <= 599
                    && providerResult.failureMessage() != null && !providerResult.failureMessage().isBlank()
                    && providerResult.failureMessage().length() <= 500;
            case CANCELLED -> true;
            case PENDING, UNKNOWN -> false;
        };
    }
}
