package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.util.Locale;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.StripeCheckoutRequest;
import com.orders.messages.orders_demo.app.payment.api.StripeCheckoutResponse;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.net.RequestOptions;
import com.stripe.param.checkout.SessionCreateParams;

/** Creates hosted Stripe Checkout sessions without changing local payment, order, or stock state. */
@Service
public class StripeCheckoutService {
    private final StripeClient stripeClient;
    private final StripeProperties stripeProperties;
    private final StripeAmountConverter stripeAmountConverter;

    public StripeCheckoutService(StripeClient stripeClient,
            StripeProperties stripeProperties,
            StripeAmountConverter stripeAmountConverter) {
        this.stripeClient = stripeClient;
        this.stripeProperties = stripeProperties;
        this.stripeAmountConverter = stripeAmountConverter;
    }

    /**
     * Creates a session for the attempt's stored total, represented by one line item.
     * Uses the local attempt ID for correlation and a stable, operation-specific idempotency key.
     * Call only after the local payment transaction has completed.
     *
     * <p>
     * Provider errors propagate without cancelling the payment or restoring stock:
     * a connection failure does not prove that Stripe did not create the session.
     * </p>
     *
     * @param stripeCheckoutRequest immutable data copied from the persisted payment attempt
     * @return Stripe's session ID and hosted checkout URL
     * @throws NullPointerException     if the request, attempt ID, amount, or currency is null
     * @throws IllegalArgumentException if the amount cannot be converted exactly
     * @throws IllegalStateException    if return URLs are missing or Stripe returns an incomplete session
     * @throws StripeException          if the SDK reports a provider or connection error
     */
    public StripeCheckoutResponse createCheckoutSession(StripeCheckoutRequest stripeCheckoutRequest)
            throws StripeException {
        Objects.requireNonNull(stripeCheckoutRequest, "Checkout request is required.");
        Objects.requireNonNull(stripeCheckoutRequest.paymentAttemptId(), "Payment attempt ID is required.");

        String successUrl = stripeCheckoutRequest.successUrl() != null
                ? stripeCheckoutRequest.successUrl()
                : stripeProperties.successUrl();
        String cancelUrl = stripeCheckoutRequest.cancelUrl() != null
                ? stripeCheckoutRequest.cancelUrl()
                : stripeProperties.cancelUrl();
        validateReturnUrls(successUrl, cancelUrl);

        long amountInMinorUnits = stripeAmountConverter.toMinorUnits(
                stripeCheckoutRequest.amount(), stripeCheckoutRequest.currency());
        String paymentAttemptId = stripeCheckoutRequest.paymentAttemptId().toString();
        String currencyCode = stripeCheckoutRequest.currency().name().toLowerCase(Locale.ROOT);

        var priceData = SessionCreateParams.LineItem.PriceData.builder()
                .setCurrency(currencyCode)
                .setUnitAmount(amountInMinorUnits)
                .setProductData(
                        SessionCreateParams.LineItem.PriceData.ProductData.builder()
                                .setName("Order payment")
                                .build())
                .build();
        var sessionCreateParams = SessionCreateParams.builder()
                .setMode(SessionCreateParams.Mode.PAYMENT)
                .setSuccessUrl(successUrl)
                .setCancelUrl(cancelUrl)
                .setClientReferenceId(paymentAttemptId)
                .putMetadata("paymentAttemptId", paymentAttemptId)
                .setPaymentIntentData(
                        SessionCreateParams.PaymentIntentData.builder()
                                .putMetadata("paymentAttemptId", paymentAttemptId)
                                .build())
                .addLineItem(
                        SessionCreateParams.LineItem.builder()
                                .setPriceData(priceData).setQuantity(1L)
                                .build())
                .build();
        var requestOptions = RequestOptions.builder()
                .setIdempotencyKey("checkout-session:" + paymentAttemptId)
                .build();

        var checkoutSession = stripeClient.v1().checkout().sessions().create(sessionCreateParams, requestOptions);

        if (checkoutSession == null
                || !StringUtils.hasText(checkoutSession.getId())
                || !StringUtils.hasText(checkoutSession.getUrl())) {

            throw new IllegalStateException("Stripe did not return a Checkout session ID and URL.");

        }

        return new StripeCheckoutResponse(checkoutSession.getId(), checkoutSession.getUrl());
    }

    /** Rejects missing return URLs before making an external request. */
    private void validateReturnUrls(String successUrl, String cancelUrl) {
        if (!StringUtils.hasText(successUrl)) {
            throw new IllegalStateException("payments.stripe.success-url is required to create Checkout sessions.");
        }
        if (!StringUtils.hasText(cancelUrl)) {
            throw new IllegalStateException("payments.stripe.cancel-url is required to create Checkout sessions.");
        }
    }
}
