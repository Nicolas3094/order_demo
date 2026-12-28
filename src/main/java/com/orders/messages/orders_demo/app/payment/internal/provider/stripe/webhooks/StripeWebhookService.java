package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeConstants;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeRefundMapper;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundTransitionService;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.MetadataStore;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.checkout.Session;
import com.stripe.net.Webhook;

/**
 * Checks Stripe webhook signatures and routes supported events to payment or refund handlers.
 * Payment handlers check local references before calling the transition service.
 * Refund events are passed to the refund transition service {@link PaymentRefundTransitionService} for validation and
 * updates. Event types that this service does not handle are ignored.
 */
@Service
public class StripeWebhookService {

    private final StripeProperties stripeProperties;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;
    private final StripeAmountConverter stripeAmountConverter;
    private final PaymentRefundTransitionService paymentRefundTransitionService;

    public StripeWebhookService(StripeProperties stripeProperties,
            PaymentAttemptRepository paymentAttemptRepository,
            PaymentAttemptTransitionService paymentAttemptTransitionService,
            StripeAmountConverter stripeAmountConverter,
            PaymentRefundTransitionService paymentRefundTransitionService) {
        this.stripeProperties = stripeProperties;
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
        this.stripeAmountConverter = stripeAmountConverter;
        this.paymentRefundTransitionService = paymentRefundTransitionService;
    }

    /**
     * Verifies the request signature before reading and routing the event.
     * Supports payment success, session expiration, asynchronous payment failure,
     * and refund creation, update and failure events.
     *
     * @param payload   original request body, unchanged, as received from Stripe
     * @param sigHeader value of the {@code Stripe-Signature} request header
     * @throws InvalidWebhookSignatureException if signature verification fails
     */
    public void handleWebhookEvent(String payload, String sigHeader) {

        Event event = obtainValidatedEvent(payload, sigHeader);

        switch (StripeWebhookEvents.getFromName(event.getType())) {

            case PAYMENT_SUCCEEDED -> handleOnSuccess(event);

            case CHECKOUT_EXPIRED -> handleOnExpire(event);

            case CHECKOUT_ASYNC_PAYMENT_FAILED -> handleOnFailure(event);

            case REFUND_CREATED, REFUND_UPDATED, REFUND_FAILED -> handleRefund(event);

            default -> {
            }
        }
    }

    /**
     * Extracts the refund and reads the local refund ID from its metadata.
     * Delegates validation and state changes to the refund transition service.
     * The event name describes what happened; the refund object's status determines
     * which state is applied locally.
     *
     * @param event signed event containing a Stripe refund.
     * @throws InvalidWebhookPayloadException if webhook payload is invalid.
     */
    private void handleRefund(Event event) {
        var refund = extractStripeObjectFromEvent(event, Refund.class);

        if (refund.getMetadata() == null) {
            throw new InvalidWebhookPayloadException("Webhook metadata must exists.");
        }

        if (!StringUtils.hasText(refund.getMetadata().get("paymentRefundId"))) {
            throw new InvalidWebhookPayloadException("Webhook metadata must contain a 'paymentRefundId'.");
        }

        UUID paymentRefundId;

        try {
            paymentRefundId = UUID.fromString(refund.getMetadata().get("paymentRefundId"));
        } catch (IllegalArgumentException e) {
            throw new InvalidWebhookPayloadException("Webhook 'paymentRefundId' must be a valid UUID.", e);
        }
        if (refund.getAmount() == null) {
            throw new InvalidWebhookPayloadException("Refund amount is required.");
        }
        if (!StringUtils.hasText(refund.getCurrency())) {
            throw new InvalidWebhookPayloadException("Refund currency is required.");
        }
        BigDecimal convertedAmount = stripeAmountConverter.toMajorUnits(refund.getAmount(), refund.getCurrency());

        paymentRefundTransitionService.transitionRefundState(
                StripeRefundMapper.toResult(refund, convertedAmount), paymentRefundId);

    }

    /**
     * Checks that the failed asynchronous checkout matches the stored session,
     * then records the payment failure using the configured code and message.
     *
     * @param event event containing the checkout session whose payment failed
     */
    private void handleOnFailure(Event event) {
        var session = extractStripeObjectFromEvent(event, Session.class);
        var persistedPayment = obtainValidatedPersistedPayment(session);

        if (!session.getId().equals(persistedPayment.getProviderCheckoutId())) {
            throw new InvalidPaymentStateException("Checkout session does not match the payment attempt.");
        }

        paymentAttemptTransitionService.markAsFailed(
                persistedPayment.getOrderId(),
                persistedPayment.getId(),
                StripeConstants.CHECKOUT_ASYNC_FAILED_CODE,
                StripeConstants.CHECKOUT_ASYNC_FAILED_MESSAGE);
    }

    /**
     * Checks that the expired checkout matches the stored session,
     * then delegates cancellation of the local payment attempt.
     *
     * @param event event containing the expired checkout session
     */
    private void handleOnExpire(Event event) {
        var session = extractStripeObjectFromEvent(event, Session.class);
        var persistedPayment = obtainValidatedPersistedPayment(session);

        if (!session.getId().equals(persistedPayment.getProviderCheckoutId())) {
            throw new InvalidPaymentStateException("Checkout session does not match the payment attempt.");
        }

        paymentAttemptTransitionService.markAsCancelled(persistedPayment.getOrderId(), persistedPayment.getId());
    }

    /**
     * Checks the local payment provider, received amount and currency before
     * recording success with the Stripe PaymentIntent reference.
     *
     * @param event event containing the successful PaymentIntent
     */
    private void handleOnSuccess(Event event) {
        var paymentIntent = extractStripeObjectFromEvent(event, PaymentIntent.class);
        var persistedPayment = obtainValidatedPersistedPayment(paymentIntent);
        long receivedAmount = paymentIntent.getAmountReceived();
        String receivedCurrency = paymentIntent.getCurrency();

        long registeredAmount = stripeAmountConverter.toMinorUnits(persistedPayment.getAmount(),
                persistedPayment.getCurrency());

        if (receivedAmount != registeredAmount
                || !receivedCurrency.equalsIgnoreCase(persistedPayment.getCurrency().name())) {
            throw new InvalidPaymentStateException(
                    "Payment attempt does not match with registered amount and/or currency.");
        }

        paymentAttemptTransitionService
                .markAsSucceeded(
                        persistedPayment.getOrderId(),
                        persistedPayment.getId(),
                        paymentIntent.getId());
    }

    /**
     * Reads {@code paymentAttemptId} from metadata and finds the matching Stripe payment.
     * Rejects missing or invalid IDs, missing payments and payments from another provider.
     *
     * @param metadataStore Stripe object containing the local payment ID
     * @return the stored payment after checking its provider
     * @throws InvalidWebhookPayloadException if the metadata ID is missing or invalid
     * @throws PaymentNotFoundException       if no local payment matches the ID
     * @throws InvalidPaymentStateException   if the payment provider is not Stripe
     */
    private PaymentAttemptEntity obtainValidatedPersistedPayment(MetadataStore<?> metadataStore) {

        String paymentAttemptId = Optional.ofNullable(metadataStore.getMetadata())
                .map(metadata -> metadata.get("paymentAttemptId"))
                .filter(value -> !value.isBlank())
                .orElseThrow(
                        () -> new InvalidWebhookPayloadException("Webhook metadata must contain a paymentAttemptId."));

        UUID paymentId;
        try {
            paymentId = UUID.fromString(paymentAttemptId);
        } catch (IllegalArgumentException exception) {
            throw new InvalidWebhookPayloadException("Webhook paymentAttemptId must be a valid UUID.");
        }

        var persistedPayment = paymentAttemptRepository.findById(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (persistedPayment.getProvider() != PaymentProvider.STRIPE) {
            throw new InvalidPaymentStateException("Payment attempt does not belong to Stripe.");
        }

        return persistedPayment;
    }

    /**
     * Builds the event using the original body, signature header and configured secret.
     * Converts a Stripe signature verification failure into the application's exception.
     *
     * @param payload   original webhook request body
     * @param sigHeader Stripe signature header
     * @return the event after signature verification
     * @throws InvalidWebhookSignatureException if signature verification fails
     */
    private Event obtainValidatedEvent(String payload, String sigHeader) {
        try {
            return Webhook.constructEvent(payload, sigHeader, stripeProperties.webhookSecret());
        } catch (SignatureVerificationException e) {
            throw new InvalidWebhookSignatureException();
        }
    }

    /**
     * Deserializes the event object and checks that it has the expected Java type.
     * This type check does not validate the object's fields.
     *
     * @param <T>   expected Stripe object type
     * @param event event containing the object
     * @param type  class expected by the handler
     * @return the deserialized object cast to the expected type
     * @throws IllegalStateException if deserialization fails or the type does not match
     */
    private static <T> T extractStripeObjectFromEvent(Event event, Class<T> type) {
        var intent = event.getDataObjectDeserializer().getObject().orElseThrow(
                () -> new IllegalStateException("Stripe event data could not be deserialized."));

        T result;

        if (!(type.isInstance(intent))) {
            throw new IllegalStateException("Expected a " + type.getSimpleName() + " for " + event.getType() + ".");
        }
        result = type.cast(intent);

        return result;
    }
}
