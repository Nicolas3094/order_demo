package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.api.RefundReason;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;
import com.orders.messages.orders_demo.app.payment.internal.refund.RefundRecoveryRequest;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.Refund;
import com.stripe.param.RefundCreateParams;

/** Reads existing Stripe refunds without creating operations or changing local state. */
@Component
public class StripeRefundProviderGateway implements RefundProviderGateway {
    private static final Logger LOGGER = LoggerFactory.getLogger(StripeRefundProviderGateway.class);

    private final StripeClient stripeClient;
    private final StripeAmountConverter stripeAmountConverter;
    private final StripeRefundService stripeRefundService;
    private static final String PAYMENT_REFUND_ID_KEY = "paymentRefundId";

    public StripeRefundProviderGateway(StripeClient stripeClient, StripeAmountConverter stripeAmountConverter,
            StripeRefundService stripeRefundService) {
        this.stripeClient = stripeClient;
        this.stripeAmountConverter = stripeAmountConverter;
        this.stripeRefundService = stripeRefundService;
    }

    @Override
    public PaymentProvider provider() {
        return PaymentProvider.STRIPE;
    }

    /**
     * Retrieves a known refund and checks its references, amount and currency.
     * Missing data, mismatches and unsupported statuses produce UNKNOWN.
     * Provider request failures are reported as exceptions, never as a failed refund.
     *
     * @param refundLookup local values expected for the provider refund
     * @return confirmed provider data, or UNKNOWN when no reliable result is available
     * @throws NullPointerException         if the lookup is null
     * @throws IllegalStateException        if a database transaction is active
     * @throws InvalidPaymentStateException if the requested provider is not Stripe
     * @throws PaymentProviderException     if the Stripe request fails
     */
    @Override
    public RefundProviderResult lookupRefund(RefundProviderLookup refundLookup) {
        Objects.requireNonNull(refundLookup, "Refund lookup is required.");

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Refund provider lookup must run outside a database transaction.");
        }
        if (refundLookup.provider() != PaymentProvider.STRIPE) {
            throw new InvalidPaymentStateException("Refund lookup is currently supported only for STRIPE.");
        }
        if (!hasExpectedRefundData(refundLookup)) {
            return unknownResult();
        }

        try {
            var stripeRefund = stripeClient.v1().refunds().retrieve(refundLookup.providerRefundId());
            if (!matchesExpectedRefund(refundLookup, stripeRefund)) {
                return unknownResult();
            }

            var refundStatus = RefundStatus.getFromName(stripeRefund.getStatus());
            if (refundStatus == RefundStatus.UNKNOWN || refundStatus == RefundStatus.CREATED
                    || (refundStatus == RefundStatus.FAILED && !StringUtils.hasText(stripeRefund.getFailureReason()))) {
                return unknownResult();
            }

            BigDecimal refundAmount = stripeAmountConverter.toMajorUnits(stripeRefund.getAmount(),
                    refundLookup.currency().getName());
            return new RefundProviderResult(refundStatus, stripeRefund.getId(), stripeRefund.getPaymentIntent(),
                    refundAmount, refundLookup.currency(), stripeRefund.getFailureReason());
        } catch (StripeException providerFailure) {
            throw new PaymentProviderException("Cannot reconcile Stripe refund.", providerFailure);
        }
    }

    @Override
    public RefundProviderResult recoverRefund(RefundRecoveryRequest refundRecoveryRequest) {

        try {
            String providerPaymentRef = refundRecoveryRequest.providerPaymentRef();
            UUID refundId = refundRecoveryRequest.paymentRefundId();

            var stripeRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                    providerPaymentRef,
                    /* metadataKey= */ PAYMENT_REFUND_ID_KEY,
                    /* metadataValue= */ refundId.toString());

            if (stripeRefund.isPresent()) {
                return StripeRefundMapper.toResult(
                        stripeRefund.get(),
                        stripeAmountConverter.toMajorUnits(
                                stripeRefund.get().getAmount(), stripeRefund.get().getCurrency()));
            }
            if (!refundRecoveryRequest.canRetryCreation()) {
                return unknownResult();
            }

            var providerResult = stripeRefundService.createRefund(refundId, providerPaymentRef);

            return StripeRefundMapper.toResult(
                    providerResult,
                    stripeAmountConverter.toMajorUnits(providerResult.getAmount(), providerResult.getCurrency()));

        } catch (PaymentProviderException | StripeException providerFailure) {
            throw new PaymentProviderException("Cannot recover Stripe refund.", providerFailure);
        }
    }

    /** Checks that the local snapshot contains enough data for a safe comparison. */
    private boolean hasExpectedRefundData(RefundProviderLookup refundLookup) {
        return StringUtils.hasText(refundLookup.providerRefundId())
                && StringUtils.hasText(refundLookup.providerPaymentRef())
                && refundLookup.amount() != null
                && refundLookup.amount().signum() > 0
                && refundLookup.currency() != null
                && refundLookup.currency() != Currency.UNKNOWN;
    }

    /** Checks provider data before allowing it to become a confirmed result. */
    private boolean matchesExpectedRefund(RefundProviderLookup refundLookup, Refund stripeRefund) {
        return stripeRefund != null
                && refundLookup.providerRefundId().equals(stripeRefund.getId())
                && refundLookup.providerPaymentRef().equals(stripeRefund.getPaymentIntent())
                && stripeRefund.getAmount() != null
                && stripeRefund.getAmount() > 0
                && refundLookup.currency().getName().equalsIgnoreCase(stripeRefund.getCurrency())
                && stripeAmountConverter.toMajorUnits(stripeRefund.getAmount(), refundLookup.currency().getName())
                        .compareTo(refundLookup.amount()) == 0;
    }

    /** Returns no confirmed outcome; callers must leave their local entities unchanged. */
    private RefundProviderResult unknownResult() {
        return new RefundProviderResult(RefundStatus.UNKNOWN, null, null, null, null, null);
    }

    @Override
    public RefundProviderResult createRefund(RefundProviderRequest refundRequest) {
        UUID refundId = refundRequest.paymentRefundId();
        String providerPaymentRef = refundRequest.providerPaymentRef();

        try {
            LOGGER.info("Requesting Stripe refund for local refund {}.", refundId);
            var stripeRefund = stripeRefundService.createRefund(
                    refundId, providerPaymentRef, toStripeReason(refundRequest.reason()));
            return StripeRefundMapper.toResult(
                    stripeRefund,
                    stripeAmountConverter.toMajorUnits(stripeRefund.getAmount(), stripeRefund.getCurrency()));

        } catch (StripeException e) {
            LOGGER.warn("Stripe refund request failed for refund {}; the provider outcome may be unknown. "
                    + "HTTP status={}, code={}, requestId={}.",
                    refundId, e.getStatusCode(), e.getCode(), e.getRequestId());
            throw new PaymentProviderException("Refunding error with Stripe.", e);
        }
    }
    /** Converts the optional business reason into the reason accepted by Stripe. */
    private RefundCreateParams.Reason toStripeReason(RefundReason refundReason) {
        return switch (refundReason) {
            case null -> null;
            case DUPLICATE -> RefundCreateParams.Reason.DUPLICATE;
            case FRAUDULENT -> RefundCreateParams.Reason.FRAUDULENT;
            case REQUESTED_BY_CUSTOMER -> RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER;
        };
    }

}
