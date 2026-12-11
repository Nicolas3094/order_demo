package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;

/** Recovers a missing refund association without creating another local attempt or reserving stock again. */
@Service
public class PaymentRefundRecoveryService {

    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundRecoveryService.class);
    private static final Duration RECOVERY_WINDOW = Duration.ofHours(23);

    private final PaymentRefundService paymentRefundService;
    private final Clock clock;
    private final RefundProviderGatewayResolver refundProviderGatewayResolver;

    public PaymentRefundRecoveryService(
            PaymentRefundService paymentRefundService,
            Clock clock,
            RefundProviderGatewayResolver refundProviderGatewayResolver) {
        this.paymentRefundService = paymentRefundService;
        this.clock = clock;
        this.refundProviderGatewayResolver = refundProviderGatewayResolver;
    }

    public Optional<RefundProviderResult> recoverRefund(UUID orderId, UUID paymentId, UUID refundId) {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund recovery must run outside a database transaction.");
        }

        LOGGER.info("Recovering refund {} for order {} and payment {}.", refundId, orderId, paymentId);

        PaymentRefundEntity recoverableRefund;
        try {
            recoverableRefund = paymentRefundService.recoverRefundPayment(orderId, paymentId, refundId);
        } catch (InvalidPaymentStateException e) {
            LOGGER.debug("Skipping recovery of refund {}: {}", refundId, e.getMessage());
            return Optional.empty();
        }

        RefundProviderGateway gateway = refundProviderGatewayResolver.resolve(recoverableRefund.getProvider());
        boolean canRetryCreation = isWithinRecoveryWindow(recoverableRefund);
        LOGGER.debug("Selected provider {} for refund {}; status={}, canRetryCreation={}.",
                recoverableRefund.getProvider(), refundId, recoverableRefund.getStatus(), canRetryCreation);

        var refundProviderResult = gateway.recoverRefund(
                new RefundRecoveryRequest(
                        refundId,
                        recoverableRefund.getProviderPaymentRef(),
                        canRetryCreation));

        switch (refundProviderResult.status()) {
            case SUCCEEDED, FAILED, CANCELLED, CREATED, PENDING, REQUIRES_ACTION:
                LOGGER.info("Provider {} returned status {} while recovering refund {}.",
                        recoverableRefund.getProvider(), refundProviderResult.status(), refundId);
                return Optional.of(refundProviderResult);
            default:
                LOGGER.warn("No usable provider result for refund {}; provider={}, status={}, canRetryCreation={}. "
                        + "Local state remains unchanged.",
                        refundId, recoverableRefund.getProvider(), refundProviderResult.status(), canRetryCreation);
                return Optional.empty();
        }
    }

    private boolean isWithinRecoveryWindow(PaymentRefundEntity paymentRefundEntity) {
        Instant now = clock.instant();
        return !now.isBefore(paymentRefundEntity.getCreatedAt())
                && now.isBefore(paymentRefundEntity.getCreatedAt().plus(RECOVERY_WINDOW));
    }

}
