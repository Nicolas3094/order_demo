package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.time.Duration;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderPolicy;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderResult;
import com.stripe.Stripe;
import com.stripe.exception.StripeException;

/** Converts general checkout data to Stripe requests without changing local payment state. */
@Component
public class StripeCheckoutProviderGateway implements CheckoutProviderGateway {
    private final StripeCheckoutService stripeCheckoutService;
    private final StripeProperties stripeProperties;

    public StripeCheckoutProviderGateway(StripeCheckoutService stripeCheckoutService, StripeProperties stripeProperties) {
        this.stripeCheckoutService = stripeCheckoutService;
        this.stripeProperties = stripeProperties;
    }

    @Override
    public PaymentProvider provider() {
        return PaymentProvider.STRIPE;
    }

    /** Leaves a margin before Stripe may discard an idempotency result after 24 hours. */
    @Override
    public CheckoutProviderPolicy policy() {
        return new CheckoutProviderPolicy(stripeProperties.successUrl(), stripeProperties.cancelUrl(),
                Stripe.API_VERSION, 1, Duration.ofHours(23));
    }

    @Override
    public CheckoutProviderResult createCheckout(CheckoutProviderRequest checkoutRequest) {
        Objects.requireNonNull(checkoutRequest, "Checkout request is required.");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Provider checkout must run outside a database transaction.");
        }
        if (!StringUtils.hasText(checkoutRequest.successUrl()) || !StringUtils.hasText(checkoutRequest.cancelUrl())) {
            throw new IllegalArgumentException("Original checkout return URLs are required.");
        }
        try {
            var stripeRequest = new StripeCheckoutRequest(checkoutRequest.paymentAttemptId(),
                    checkoutRequest.amount(), checkoutRequest.currency(), checkoutRequest.successUrl(), checkoutRequest.cancelUrl());
            var stripeResponse = stripeCheckoutService.createCheckoutSession(stripeRequest);
            return new CheckoutProviderResult(stripeResponse.sessionId(), stripeResponse.checkoutUrl());
        } catch (StripeException providerFailure) {
            throw new PaymentProviderException(
                    "Payment checkout could not be initialized. Retry with the same idempotency key.", providerFailure);
        }
    }
}
