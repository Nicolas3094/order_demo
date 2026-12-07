package com.orders.messages.orders_demo.app.payment.internal.refund;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentRefundNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.stripe.model.Refund;

/**
 * Checks Stripe refund data and updates the matching local refund.
 * The refund row is locked during the transaction to coordinate concurrent updates.
 * The entity controls which state changes are allowed.
 */
@Service
public class PaymentRefundTransitionService {
    private final PaymentRefundRepository paymentRefundRepository;
    private final StripeAmountConverter stripeAmountConverter;

    public PaymentRefundTransitionService(
            PaymentRefundRepository paymentRefundRepository, StripeAmountConverter stripeAmountConverter) {
        this.paymentRefundRepository = paymentRefundRepository;
        this.stripeAmountConverter = stripeAmountConverter;
    }

    /**
     * Locks the local refund, validates the Stripe data and applies the received status.
     * The transition assigns the Stripe refund ID if no reference is stored yet.
     * All changes are committed together, or rolled back if an exception occurs.
     *
     * @param stripeRefund    refund data received from Stripe
     * @param paymentRefundId local refund ID read from the webhook metadata
     * @throws PaymentRefundNotFoundException if the local refund does not exist
     * @throws InvalidWebhookPayloadException if a required field is missing or blank
     * @throws PaymentProviderException       if the local provider is not Stripe
     * @throws InvalidPaymentStateException   if the data does not match or the
     *                                        entity rejects the state change
     * @throws IllegalStateException          if the Stripe status is not supported
     */
    @Transactional
    public void transitionRefundState(Refund stripeRefund, UUID paymentRefundId) {

        var persistedRefund = paymentRefundRepository.findByIdForUpdate(paymentRefundId)
                .orElseThrow(PaymentRefundNotFoundException::new);

        validateRefunds(stripeRefund, persistedRefund);

        var stripeStatus = RefundStatus.getFromName(stripeRefund.getStatus());
        boolean isADelayedStripeEvent = RefundStatus.SUCCEEDED == persistedRefund.getStatus()
                && (RefundStatus.PENDING == stripeStatus || RefundStatus.REQUIRES_ACTION == stripeStatus);

        if (isADelayedStripeEvent) {
            return;
        }

        switch (RefundStatus.getFromName(stripeRefund.getStatus())) {
            case PENDING -> persistedRefund.markAsPending(stripeRefund.getId());

            case SUCCEEDED -> persistedRefund.markAsSucceeded(stripeRefund.getId());

            case FAILED ->
                persistedRefund.markAsFailed(stripeRefund.getId(), stripeRefund.getFailureReason());

            case REQUIRES_ACTION -> persistedRefund.markAsRequiresAction(stripeRefund.getId());

            case CANCELLED -> persistedRefund.markAsCancelled(stripeRefund.getId());

            default -> throw new IllegalStateException("Unknown Stripe refund status.");
        }

        paymentRefundRepository.save(persistedRefund);

    }

    /**
     * Checks the provider, Stripe refund ID, original payment reference, amount and currency.
     * A stored provider refund ID must match the received ID. A missing local reference
     * is allowed because the transition will assign it after validation.
     * This method does not change the entity.
     *
     * @param stripeRefund    Stripe data to check
     * @param persistedRefund locked local refund used for comparison
     * @throws PaymentProviderException       if the local provider is not Stripe
     * @throws InvalidWebhookPayloadException if the refund ID, payment reference, amount,
     *                                        currency or status is missing, or a required text field is blank
     * @throws InvalidPaymentStateException   if the payment reference, amount, currency
     *                                        or stored refund reference differs
     */
    private void validateRefunds(Refund stripeRefund, PaymentRefundEntity persistedRefund) {

        if (PaymentProvider.STRIPE != persistedRefund.getProvider()) {
            throw new PaymentProviderException("Refund works with Stripe only.");
        }

        if (!StringUtils.hasText(stripeRefund.getId())) {
            throw new InvalidWebhookPayloadException("Webhook refund ID is required.");
        }

        if (!StringUtils.hasText(stripeRefund.getPaymentIntent())) {
            throw new InvalidWebhookPayloadException("Webhook refund payment intent is required.");
        }

        if (!stripeRefund.getPaymentIntent().equals(persistedRefund.getProviderPaymentRef())) {
            throw new InvalidPaymentStateException("Payment intent does not match.");
        }

        if (stripeRefund.getAmount() == null) {
            throw new InvalidWebhookPayloadException("Webhook refund amount is required.");
        }

        if (!StringUtils.hasText(stripeRefund.getCurrency())) {
            throw new InvalidWebhookPayloadException("Webhook refund currency is required.");
        }

        if (!StringUtils.hasText(stripeRefund.getStatus())) {
            throw new InvalidWebhookPayloadException("Webhook refund status is required.");
        }

        long persistedAmount = stripeAmountConverter.toMinorUnits(
                persistedRefund.getAmount(), persistedRefund.getCurrency());

        if (stripeRefund.getAmount() != persistedAmount
                || !stripeRefund.getCurrency().equalsIgnoreCase(persistedRefund.getCurrency().name())) {
            throw new InvalidPaymentStateException(
                    "Refund attempt does not match with registered amount and/or currency.");
        }

        if (persistedRefund.getProviderRefundId() != null
                && !stripeRefund.getId().equals(persistedRefund.getProviderRefundId())) {
            throw new InvalidPaymentStateException("Refund reference does not match with registered one.");
        }

    }

}
