package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;

/**
 * Validates provider-independent refund data and updates the matching local refund.
 * Each update locks the refund row within a transaction. Provider adapters are
 * responsible for converting external references, statuses, currencies and amounts.
 */
@Service
public class PaymentRefundTransitionService {
    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundTransitionService.class);

    private final PaymentRefundRepository paymentRefundRepository;
    private final OrderInternalApi orderInternalApi;

    public PaymentRefundTransitionService(PaymentRefundRepository paymentRefundRepository,
            OrderInternalApi orderInternalApi) {
        this.paymentRefundRepository = paymentRefundRepository;
        this.orderInternalApi = orderInternalApi;
    }

    /**
     * Locks the refund, validates normalized provider data and applies its status.
     * Repeated results keep the same state. Pending or action-required results are
     * ignored after success, while a later confirmed failure can still be applied.
     * Provider references and state changes are committed together.
     *
     * @param refundProviderResult normalized provider data, with amounts in major units
     * @param paymentRefundId      ID of the local refund
     * @return the current refund details, including unchanged success for delayed results
     * @throws PaymentRefundNotFoundException if the local refund does not exist
     * @throws InvalidWebhookPayloadException if a required field is missing or blank
     * @throws InvalidPaymentStateException   if data differs or the state change is invalid
     * @throws IllegalStateException          if the received status cannot be applied
     */
    @Transactional
    public PaymentRefundResponse transitionRefundState(
            RefundProviderResult refundProviderResult, UUID paymentRefundId) {
        Objects.requireNonNull(refundProviderResult, "Refund provider result is required.");

        var persistedRefund = paymentRefundRepository.findByIdForUpdate(paymentRefundId)
                .orElseThrow(PaymentRefundNotFoundException::new);

        validateRefundResult(refundProviderResult, persistedRefund);

        var providerRefundStatus = refundProviderResult.status();
        boolean isDelayedProviderEvent = persistedRefund.getStatus() == RefundStatus.SUCCEEDED
                && (providerRefundStatus == RefundStatus.PENDING
                        || providerRefundStatus == RefundStatus.REQUIRES_ACTION);

        if (isDelayedProviderEvent) {
            LOGGER.warn("Is a delayed event.");
            return PaymentRefundMapper.toResponse(persistedRefund);
        }

        switch (providerRefundStatus) {
            case PENDING -> persistedRefund.markAsPending(refundProviderResult.providerRefundId());
            case SUCCEEDED -> {

                if (RefundStatus.SUCCEEDED == persistedRefund.getStatus()) {
                    LOGGER.debug("Ignoring repeated success for refund {}.", paymentRefundId);
                    return PaymentRefundMapper.toResponse(persistedRefund);
                }

                persistedRefund.markAsSucceeded(refundProviderResult.providerRefundId());
                orderInternalApi.markAsRefunded(persistedRefund.getPaymentAttempt().getOrderId());
            }
            case FAILED -> {
                if (RefundStatus.SUCCEEDED == persistedRefund.getStatus()) {
                    orderInternalApi.restorePaidAfterRefundFailure(persistedRefund.getPaymentAttempt().getOrderId());
                }

                persistedRefund.markAsFailed(
                        refundProviderResult.providerRefundId(), refundProviderResult.failureReason());

            }
            case REQUIRES_ACTION -> persistedRefund.markAsRequiresAction(refundProviderResult.providerRefundId());
            case CANCELLED -> persistedRefund.markAsCancelled(refundProviderResult.providerRefundId());
            default -> throw new IllegalStateException("Unknown refund status.");
        }

        return PaymentRefundMapper.toResponse(paymentRefundRepository.saveAndFlush(persistedRefund));
    }

    /**
     * Checks required fields and compares references, amount and currency with the
     * stored refund. A missing local provider reference can be assigned by the transition.
     * Validation does not change the entity and runs before delayed results are ignored.
     */
    private void validateRefundResult(RefundProviderResult refundProviderResult, PaymentRefundEntity persistedRefund) {
        if (!StringUtils.hasText(refundProviderResult.providerRefundId())) {
            throw new InvalidWebhookPayloadException("Refund provider reference is required.");
        }
        if (!StringUtils.hasText(refundProviderResult.providerPaymentRef())) {
            throw new InvalidWebhookPayloadException("Refund payment reference is required.");
        }
        if (!refundProviderResult.providerPaymentRef().equals(persistedRefund.getProviderPaymentRef())) {
            throw new InvalidPaymentStateException("Refund payment reference does not match.");
        }
        if (refundProviderResult.amount() == null) {
            throw new InvalidWebhookPayloadException("Refund amount is required.");
        }
        if (refundProviderResult.currency() == null) {
            throw new InvalidWebhookPayloadException("Refund currency is required.");
        }
        if (refundProviderResult.status() == null) {
            throw new InvalidWebhookPayloadException("Refund status is required.");
        }
        if (refundProviderResult.amount().compareTo(persistedRefund.getAmount()) != 0
                || refundProviderResult.currency() != persistedRefund.getCurrency()) {
            throw new InvalidPaymentStateException("Refund amount or currency does not match the registered refund.");
        }
        if (persistedRefund.getProviderRefundId() != null
                && !refundProviderResult.providerRefundId().equals(persistedRefund.getProviderRefundId())) {
            throw new InvalidPaymentStateException("Refund reference does not match the registered reference.");
        }
    }
}
