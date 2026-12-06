package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.util.Objects;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderOutcome;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderResult;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;

/** Reads Stripe checkout outcomes without creating charges or changing local payment state. */
@Component
public class StripePaymentProviderGateway implements PaymentProviderGateway {
    private final StripeClient stripeClient;
    private final StripeAmountConverter stripeAmountConverter;
    private final StripeAsyncPaymentFailureLookup asyncFailureLookup;

    public StripePaymentProviderGateway(StripeClient stripeClient, StripeAmountConverter stripeAmountConverter,
            StripeAsyncPaymentFailureLookup asyncFailureLookup) {
        this.stripeClient = stripeClient;
        this.stripeAmountConverter = stripeAmountConverter;
        this.asyncFailureLookup = asyncFailureLookup;
    }

    /**
     * Looks up the stored checkout and verifies a successful PaymentIntent against the local amount,
     * currency and any known provider reference. Only an expired, unpaid checkout confirms cancellation.
     * Missing identifiers, inconsistent responses and unrecognized states remain unknown; an unpaid
     * session or a retryable payment failure never releases stock through this gateway.
     * A completed unpaid checkout can fail only after a matching async-failure event is found;
     * the current intent must still indicate failure and match the local amount and currency.
     *
     * @param paymentLookup immutable values read from the local attempt
     * @return a confirmed outcome or a pending/unknown result for a later reconciliation
     * @throws InvalidPaymentStateException if the requested provider is not Stripe
     * @throws IllegalStateException        if a database transaction is active during the provider lookup
     * @throws PaymentProviderException     if Stripe cannot be queried; the original cause is preserved
     */
    @Override
    public PaymentProviderResult lookupPayment(PaymentProviderLookup paymentLookup) {
        Objects.requireNonNull(paymentLookup, "Payment lookup is required.");

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Payment provider lookup must run outside a database transaction.");
        }

        if (paymentLookup.provider() != PaymentProvider.STRIPE) {
            throw new InvalidPaymentStateException("Payment lookup is currently supported only for STRIPE.");
        }

        if (!StringUtils.hasText(paymentLookup.providerCheckoutId())) {
            return result(PaymentProviderOutcome.UNKNOWN);
        }

        try {
            var checkoutSession = stripeClient.v1().checkout().sessions().retrieve(paymentLookup.providerCheckoutId());

            if (checkoutSession == null || !paymentLookup.providerCheckoutId().equals(checkoutSession.getId())) {
                return result(PaymentProviderOutcome.UNKNOWN);
            }

            if ("expired".equals(checkoutSession.getStatus()) && "unpaid".equals(checkoutSession.getPaymentStatus())) {
                return result(PaymentProviderOutcome.CANCELLED);
            }

            if ("open".equals(checkoutSession.getStatus()) && "unpaid".equals(checkoutSession.getPaymentStatus())) {
                return result(PaymentProviderOutcome.PENDING);
            }

            if ("complete".equals(checkoutSession.getStatus())
                    && ("paid".equals(checkoutSession.getPaymentStatus())
                            || "unpaid".equals(checkoutSession.getPaymentStatus()))) {
                return lookupCompletedCheckout(paymentLookup, checkoutSession);
            }

            return result(PaymentProviderOutcome.UNKNOWN);

        } catch (StripeException providerFailure) {
            throw new PaymentProviderException("Cannot reconcile Stripe payment.", providerFailure);
        }
    }

    /** Resolves the session's PaymentIntent; session completion alone does not confirm a successful charge. */
    private PaymentProviderResult lookupCompletedCheckout(PaymentProviderLookup paymentLookup, Session checkoutSession)
            throws StripeException {

        String paymentIntentId = checkoutSession.getPaymentIntent();

        if (!StringUtils.hasText(paymentIntentId)
                || (StringUtils.hasText(paymentLookup.providerRef())
                        && !paymentIntentId.equals(paymentLookup.providerRef()))) {
            return result(PaymentProviderOutcome.UNKNOWN);
        }

        var paymentIntent = stripeClient.v1().paymentIntents().retrieve(paymentIntentId);

        if (paymentIntent == null || !paymentIntentId.equals(paymentIntent.getId())
                || paymentIntent.getStatus() == null) {
            return result(PaymentProviderOutcome.UNKNOWN);
        }

        if (!"succeeded".equals(paymentIntent.getStatus())) {
            if ("unpaid".equals(checkoutSession.getPaymentStatus())
                    && ("requires_payment_method".equals(paymentIntent.getStatus())
                            || "canceled".equals(paymentIntent.getStatus()))
                    && matchesExpectedPayment(paymentLookup, paymentIntent.getAmount(), paymentIntent.getCurrency())
                    && asyncFailureLookup.hasConfirmedAsyncFailure(checkoutSession.getId(), paymentIntentId)) {
                return new PaymentProviderResult(PaymentProviderOutcome.FAILED, null,
                        StripeConstants.CHECKOUT_ASYNC_FAILED_CODE, StripeConstants.CHECKOUT_ASYNC_FAILED_MESSAGE);
            }
            return switch (paymentIntent.getStatus()) {
                case "processing",
                        "requires_action",
                        "requires_capture",
                        "requires_confirmation",
                        "requires_payment_method" ->
                    result(PaymentProviderOutcome.PENDING);
                default -> result(PaymentProviderOutcome.UNKNOWN);
            };
        }

        if (paymentLookup.amount() == null || paymentLookup.currency() == null
                || paymentIntent.getAmountReceived() == null
                || !paymentLookup.currency().name().equalsIgnoreCase(paymentIntent.getCurrency())) {
            return result(PaymentProviderOutcome.UNKNOWN);
        }

        long expectedAmount = stripeAmountConverter.toMinorUnits(paymentLookup.amount(), paymentLookup.currency());

        if (paymentIntent.getAmountReceived() != expectedAmount) {
            return result(PaymentProviderOutcome.UNKNOWN);
        }

        return new PaymentProviderResult(PaymentProviderOutcome.SUCCEEDED, paymentIntentId, null, null);
    }

    private boolean matchesExpectedPayment(PaymentProviderLookup lookup, Long amount, String currency) {
        return lookup.amount() != null && lookup.currency() != null && amount != null
                && lookup.currency().name().equalsIgnoreCase(currency)
                && amount == stripeAmountConverter.toMinorUnits(lookup.amount(), lookup.currency());
    }

    private PaymentProviderResult result(PaymentProviderOutcome outcome) {
        return new PaymentProviderResult(outcome, null, null, null);
    }
}
