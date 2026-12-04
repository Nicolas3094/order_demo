package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.Event;
import com.stripe.model.MetadataStore;
import com.stripe.model.PaymentIntent;
import com.stripe.model.checkout.Session;
import com.stripe.net.Webhook;

@Service
public class StripeWebhookService {

    private static final int ASYNC_PAYMENT_FAILURE_CODE = 402;
    private static final String ASYNC_PAYMENT_FAILURE_MESSAGE = "Stripe asynchronous payment failed.";

    private final StripeProperties stripeProperties;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;
    private final StripeAmountConverter stripeAmountConverter;

    public StripeWebhookService(StripeProperties stripeProperties, PaymentAttemptRepository paymentAttemptRepository,
            PaymentAttemptTransitionService paymentAttemptTransitionService,
            StripeAmountConverter stripeAmountConverter) {
        this.stripeProperties = stripeProperties;
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
        this.stripeAmountConverter = stripeAmountConverter;
    }

    public void handleWebhookEvent(String payload, String sigHeader) {

        Event event = obtainValidatedEvent(payload, sigHeader);

        switch (event.getType()) {
            case "payment_intent.succeeded" -> handleOnSuccess(event);
            case "checkout.session.expired" -> handleOnExpire(event);
            case "checkout.session.async_payment_failed" -> handleOnFailure(event);
            default -> {
            }
        }
    }

    private void handleOnFailure(Event event) {
        var session = obtainValidatedPaymentSession(event);
        var persistedPayment = obtainValidatedPersistedPayment(session);

        if (!session.getId().equals(persistedPayment.getProviderCheckoutId())) {
            throw new InvalidPaymentStateException("Checkout session does not match the payment attempt.");
        }

        paymentAttemptTransitionService.markAsFailed(
                persistedPayment.getOrderId(),
                persistedPayment.getId(),
                ASYNC_PAYMENT_FAILURE_CODE,
                ASYNC_PAYMENT_FAILURE_MESSAGE);
    }

    private void handleOnExpire(Event event) {
        var session = obtainValidatedPaymentSession(event);
        var persistedPayment = obtainValidatedPersistedPayment(session);

        if (!session.getId().equals(persistedPayment.getProviderCheckoutId())) {
            throw new InvalidPaymentStateException("Checkout session does not match the payment attempt.");
        }

        paymentAttemptTransitionService.markAsCancelled(persistedPayment.getOrderId(), persistedPayment.getId());
    }

    private void handleOnSuccess(Event event) {
        var paymentIntent = obtainValidatedPaymentIntent(event);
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

    private Event obtainValidatedEvent(String payload, String sigHeader) {
        try {
            return Webhook.constructEvent(payload, sigHeader, stripeProperties.webhookSecret());
        } catch (SignatureVerificationException e) {
            throw new InvalidWebhookSignatureException();
        }
    }

    private static PaymentIntent obtainValidatedPaymentIntent(Event event) {
        var intent = event.getDataObjectDeserializer().getObject().orElseThrow(
                () -> new IllegalStateException("Stripe event data could not be deserialized."));

        if (!(intent instanceof PaymentIntent paymentIntent)) {
            throw new IllegalStateException("Expected a PaymentIntent for " + event.getType() + ".");
        }

        return paymentIntent;

    }

    private static Session obtainValidatedPaymentSession(Event event) {
        var intent = event.getDataObjectDeserializer().getObject().orElseThrow(
                () -> new IllegalStateException("Stripe event data could not be deserialized."));

        if (!(intent instanceof Session session)) {
            throw new IllegalStateException("Expected a Session for " + event.getType() + ".");
        }

        return session;
    }
}
