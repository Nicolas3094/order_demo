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
import org.springframework.util.StringUtils;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutRecoveryService;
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

/**
 * Checks the provider's payment status when a local attempt stays in PROCESSING.
 * This helps recover payment results when a webhook has not arrived.
 * The job only checks existing payments; it does not create charges.
 *
 * <p>
 * By default, it checks attempts with no updates for at least 15 minutes, in batches
 * of 100. This does not mean the payment has expired. The first run starts after
 * 60 seconds, and each new run starts 60 seconds after the previous one finishes.
 * </p>
 *
 * <p>
 * Database reads and updates use separate short transactions. Calls to the provider
 * run outside these transactions. If one payment fails, the job continues with the others.
 * </p>
 */
@Component
public class PaymentReconciliationJob {
    private static final Logger logger = LoggerFactory.getLogger(PaymentReconciliationJob.class);

    private final PaymentAttemptRepository paymentRepository;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;
    private final ObjectProvider<PaymentProviderGateway> providerGateway;
    private final Clock clock;
    private final PaymentCheckoutRecoveryService checkoutRecoveryService;
    /** Time without updates before a processing payment can be checked. */
    private final Duration processingTimeout;
    /** Maximum number of payments returned by each query. */
    private final int batchSize;
    /** Reads payment data in a short, separate transaction. */
    private final TransactionTemplate readTransaction;
    /** Saves payment, order and stock changes in a separate transaction. */
    private final TransactionTemplate outcomeTransaction;

    /**
     * Creates the job and its read and update transactions.
     * Both use {@code REQUIRES_NEW}: they open their own transaction and temporarily
     * suspend an existing one. The read transaction is marked read-only.
     *
     * @param paymentRepository               finds payments that need checking and reads their data
     * @param paymentAttemptTransitionService updates payment, order and stock together
     * @param providerGateway                 finds the provider gateway; the job skips the run if none exists
     * @param transactionManager              manages database transactions
     * @param clock                           provides the current time
     * @param processingTimeout               minimum time without updates; property
     *                                        {@code payments.reconciliation.processing-timeout}, default {@code PT15M}
     * @param batchSize                       query limit; property {@code payments.reconciliation.batch-size}, default
     *                                        100
     * @throws IllegalArgumentException if the timeout or batch size is zero or negative
     */
    public PaymentReconciliationJob(
            PaymentAttemptRepository paymentRepository,
            PaymentAttemptTransitionService paymentAttemptTransitionService,
            ObjectProvider<PaymentProviderGateway> providerGateway,
            PlatformTransactionManager transactionManager,
            Clock clock,
            PaymentCheckoutRecoveryService checkoutRecoveryService,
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
        this.checkoutRecoveryService = checkoutRecoveryService;
        this.processingTimeout = processingTimeout;
        this.batchSize = batchSize;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.outcomeTransaction = new TransactionTemplate(transactionManager);
        this.outcomeTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Checks processing payments whose last update is at least {@code processingTimeout} old.
     * The time limit is calculated once at the start of each run.
     *
     * <p>
     * Payments are read in batches ordered by UUID. A null cursor starts the first batch.
     * Each next query reads IDs greater than the last ID from the previous batch.
     * The loop stops when a query returns an empty list. UUID order is not date order.
     * </p>
     *
     * <p>
     * The cursor moves forward even when a payment fails or remains pending.
     * These payments can be checked again on the next run. Unknown or incomplete results
     * leave the payment and reserved stock unchanged.
     * </p>
     *
     * <p>
     * {@code NOT_SUPPORTED} temporarily suspends any caller transaction. The read and
     * update blocks open their own transactions. This does not block other job runs or
     * webhooks; state checks and {@code @Version} protect against conflicting updates.
     * </p>
     *
     * <p>
     * {@code payments.reconciliation.initial-delay} controls the wait before the first run.
     * {@code payments.reconciliation.fixed-delay} controls the wait after each run finishes.
     * Both default to 60000 milliseconds.
     * </p>
     */
    @Scheduled(fixedDelayString = "${payments.reconciliation.fixed-delay:60000}", initialDelayString = "${payments.reconciliation.initial-delay:60000}")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void reconcileProcessingPayments() {

        PaymentProviderGateway gateway = providerGateway.getIfAvailable();

        if (gateway == null) {
            logger.debug("Payment reconciliation skipped: no provider gateway is configured.");
            return;
        }

        Instant deadline = clock.instant().minus(processingTimeout);
        UUID cursor = null;
        List<UUID> outdatedPaymentsList;

        do {
            outdatedPaymentsList = paymentRepository.findProcessingPaymentIdsDueForReconciliation(
                    PaymentStatus.PROCESSING,
                    deadline,
                    cursor,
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
                cursor = outdatedPaymentsList.getLast();
            }

        } while (!outdatedPaymentsList.isEmpty());
    }

    /**
     * Reads one payment, asks the provider for its status, and saves a confirmed result.
     * The read transaction ends before the provider call. Payments that no longer exist,
     * are no longer processing, or have a newer update are skipped.
     *
     * <p>
     * Before saving, a new transaction reads the payment again. If a webhook or another
     * operation already changed its state, the job skips it. Otherwise, the transition
     * service updates the payment, order and stock in this same transaction.
     * If an update fails, these local changes roll back together.
     * </p>
     *
     * @param paymentId payment to check
     * @param deadline  latest update time allowed for this run, including this exact time
     * @param gateway   checks the provider outside database transactions
     * @throws RuntimeException if checking or updating fails; the caller logs the error and continues
     */
    private void reconcilePayment(UUID paymentId, Instant deadline, PaymentProviderGateway gateway) {

        PaymentAttemptEntity paymentSnapshot = readTransaction.execute(
                status -> paymentRepository.findById(paymentId).orElse(null));

        if (paymentSnapshot == null
                || paymentSnapshot.getStatus() != PaymentStatus.PROCESSING
                || paymentSnapshot.getUpdatedAt().isAfter(deadline)) {
            return;
        }

        if (!StringUtils.hasText(paymentSnapshot.getProviderCheckoutId())) {

            var recoveredCheckout = checkoutRecoveryService.recoverCheckout(paymentSnapshot.getOrderId(), paymentId);

            if (recoveredCheckout.isEmpty()) {
                logger.warn(
                        "Checkout for payment {} cannot be recovered automatically; provider confirmation is required.",
                        paymentId);
                return;
            }

            paymentSnapshot = readTransaction.execute(status -> paymentRepository.findById(paymentId).orElse(null));

            if (paymentSnapshot == null || paymentSnapshot.getStatus() != PaymentStatus.PROCESSING) {
                return;
            }
        }

        var paymentLookup = new PaymentProviderLookup(
                paymentSnapshot.getProvider(),
                paymentSnapshot.getProviderCheckoutId(),
                paymentSnapshot.getProviderRef(),
                paymentSnapshot.getAmount(),
                paymentSnapshot.getCurrency());

        PaymentProviderResult providerResult = gateway.lookupPayment(paymentLookup);

        if (!hasConfirmedOutcome(providerResult)) {
            return;
        }

        outcomeTransaction.executeWithoutResult(status -> {
            var currentPayment = paymentRepository.findById(paymentId).orElse(null);

            if (currentPayment == null || currentPayment.getStatus() != PaymentStatus.PROCESSING) {
                return;
            }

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

    /**
     * Checks whether the provider returned enough details to update the payment.
     * Success needs a reference with 1 to 100 characters and at least one non-space character.
     * Failure needs a code from 400 to 599 and a message with 1 to 500 characters that is not blank.
     * Cancellation needs no extra details; the gateway must already have confirmed it.
     *
     * <p>
     * This method checks the result's required fields. The gateway checks the provider's
     * amount and currency. The transition service checks whether the local state can change.
     * </p>
     *
     * @param providerResult provider response, which may be null
     * @return true for a complete success, failure or cancellation result;
     *         false for pending, unknown, missing or incomplete results
     */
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
