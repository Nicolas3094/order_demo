package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.UUID;
import java.util.Optional;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.StripeCheckoutRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

/** Owns short local checkout transactions; no external provider is called while a row is locked. */
@Service
// TODO: Usar gateways para el checkout, no proveedores especificos.
public class PaymentCheckoutStateService {
    private final PaymentAttemptRepository paymentRepository;
    private final PaymentAttemptTransitionService paymentTransitionService;
    private final PaymentCheckoutRequestRepository checkoutRequestRepository;
    private final StripeProperties stripeProperties;
    private final Clock clock;
    private static final Duration RECOVERY_WINDOW = Duration.ofHours(23);

    public PaymentCheckoutStateService(PaymentAttemptRepository paymentRepository,
            PaymentAttemptTransitionService paymentTransitionService,
            PaymentCheckoutRequestRepository checkoutRequestRepository, StripeProperties stripeProperties,
            Clock clock) {
        this.paymentRepository = paymentRepository;
        this.paymentTransitionService = paymentTransitionService;
        this.checkoutRequestRepository = checkoutRequestRepository;
        this.stripeProperties = stripeProperties;
        this.clock = clock;
    }

    /**
     * Locks and validates an attempt, then commits PROCESSING before external communication.
     * Existing processing attempts are reused without repeating the transition.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt returned by local idempotent creation
     * @param provider  expected provider, checked even for reused idempotency keys
     * @return detached values for provider communication or reuse of a stored checkout
     */
    @Transactional
    public PaymentCheckoutData prepareCheckout(UUID orderId, UUID paymentId, PaymentProvider provider) {

        var payment = findLockedPayment(orderId, paymentId, provider);

        if (PaymentStatus.CREATED == payment.getStatus()) {

            storeFirstRequest(payment);

            paymentTransitionService.startProcessing(orderId, paymentId);

        } else if (PaymentStatus.PROCESSING != payment.getStatus()) {
            throw new InvalidPaymentStateException("Only created or processing payments can open checkout.");
        }

        if (payment.getProviderCheckoutId() != null) {
            return checkoutData(payment, null);
        }

        var storedRequest = checkoutRequestRepository.findById(paymentId)
                .orElseThrow(() -> new InvalidPaymentStateException(
                        "Original checkout request is not available for recovery."));

        validateRecoveryWindow(storedRequest);

        return checkoutData(payment, storedRequest.toStripeRequest());
    }

    /**
     * Persists both external values atomically. The row lock makes repeated equal associations a no-op;
     * a different association or a state changed during the provider call is rejected.
     */
    @Transactional
    public PaymentCheckoutResponse associateCheckout(
            UUID orderId,
            UUID paymentId,
            PaymentProvider provider,
            String providerCheckoutId,
            String checkoutUrl) {

        var payment = findLockedPayment(orderId, paymentId, provider);

        payment.associateCheckout(providerCheckoutId, checkoutUrl);

        paymentRepository.flush();

        return new PaymentCheckoutResponse(
                payment.getId(),
                payment.getProvider(),
                payment.getProviderCheckoutId(),
                payment.getCheckoutUrl());
    }

    /**
     * Reads a stored request without changing it. Missing or old requests cannot be replayed automatically.
     * The 23-hour limit leaves a margin before Stripe may remove its idempotency result after 24 hours.
     */
    @Transactional(readOnly = true)
    public Optional<PaymentCheckoutData> findRecoverableCheckout(UUID orderId, UUID paymentId) {

        var payment = paymentRepository.findById(paymentId).orElseThrow(PaymentNotFoundException::new);

        if (!orderId.equals(payment.getOrderId())) {
            throw new PaymentNotFoundException();
        }

        if (payment.getProvider() != PaymentProvider.STRIPE || payment.getStatus() != PaymentStatus.PROCESSING) {
            return Optional.empty();
        }

        if (StringUtils.hasText(payment.getProviderCheckoutId())) {
            return Optional.of(checkoutData(payment, null));
        }

        return checkoutRequestRepository.findById(paymentId)
                .filter(this::isWithinRecoveryWindow)
                .map(request -> checkoutData(payment, request.toStripeRequest()));
    }

    private void storeFirstRequest(PaymentAttemptEntity payment) {

        if (checkoutRequestRepository.existsById(payment.getId())) {
            return;
        }

        if (!StringUtils.hasText(stripeProperties.successUrl()) || !StringUtils.hasText(stripeProperties.cancelUrl())) {
            throw new IllegalStateException("Stripe return URLs are required before preparing a checkout.");
        }

        var request = new StripeCheckoutRequest(
                payment.getId(),
                payment.getAmount(),
                payment.getCurrency(),
                stripeProperties.successUrl(),
                stripeProperties.cancelUrl());

        checkoutRequestRepository.save(new PaymentCheckoutRequestEntity(payment, request, clock.instant()));
    }

    private boolean isWithinRecoveryWindow(PaymentCheckoutRequestEntity request) {
        Instant now = clock.instant();
        return request.usesCurrentRequestFormat() && !now.isBefore(request.getPreparedAt())
                && now.isBefore(request.getPreparedAt().plus(RECOVERY_WINDOW));
    }

    private void validateRecoveryWindow(PaymentCheckoutRequestEntity request) {
        if (!isWithinRecoveryWindow(request)) {
            throw new InvalidPaymentStateException("Checkout recovery requires manual provider confirmation.");
        }
    }

    private PaymentCheckoutData checkoutData(PaymentAttemptEntity payment, StripeCheckoutRequest request) {
        return new PaymentCheckoutData(payment.getId(),
                payment.getProvider(),
                payment.getAmount(),
                payment.getCurrency(),
                payment.getProviderCheckoutId(),
                payment.getCheckoutUrl(),
                request);
    }

    private PaymentAttemptEntity findLockedPayment(UUID orderId, UUID paymentId, PaymentProvider provider) {

        var payment = paymentRepository.findByIdForUpdate(paymentId).orElseThrow(PaymentNotFoundException::new);

        if (!orderId.equals(payment.getOrderId())) {
            throw new PaymentNotFoundException();
        }

        if (payment.getProvider() != provider) {
            throw new InvalidPaymentStateException("Payment provider does not match the requested provider.");
        }

        return payment;
    }
}
