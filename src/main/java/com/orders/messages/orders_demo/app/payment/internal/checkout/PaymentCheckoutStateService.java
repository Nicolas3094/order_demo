package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.UUID;
import java.util.Optional;
import java.time.Clock;
import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderPolicy;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

/** Owns short local checkout transactions; no external provider is called while a row is locked. */
@Service
public class PaymentCheckoutStateService {
    private final PaymentAttemptRepository paymentRepository;
    private final PaymentAttemptTransitionService paymentTransitionService;
    private final PaymentCheckoutRequestRepository checkoutRequestRepository;
    private final CheckoutProviderGatewayResolver checkoutGatewayResolver;
    private final Clock clock;

    public PaymentCheckoutStateService(PaymentAttemptRepository paymentRepository,
            PaymentAttemptTransitionService paymentTransitionService,
            PaymentCheckoutRequestRepository checkoutRequestRepository, CheckoutProviderGatewayResolver checkoutGatewayResolver,
            Clock clock) {
        this.paymentRepository = paymentRepository;
        this.paymentTransitionService = paymentTransitionService;
        this.checkoutRequestRepository = checkoutRequestRepository;
        this.checkoutGatewayResolver = checkoutGatewayResolver;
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

        validateRecoveryWindow(storedRequest, payment.getProvider());

        return checkoutData(payment, storedRequest.toProviderRequest());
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
     * The selected provider defines the replay window and compatible request versions.
     */
    @Transactional(readOnly = true)
    public Optional<PaymentCheckoutData> findRecoverableCheckout(UUID orderId, UUID paymentId) {

        var payment = paymentRepository.findById(paymentId).orElseThrow(PaymentNotFoundException::new);

        if (!orderId.equals(payment.getOrderId())) {
            throw new PaymentNotFoundException();
        }

        if (payment.getStatus() != PaymentStatus.PROCESSING) {
            return Optional.empty();
        }

        if (StringUtils.hasText(payment.getProviderCheckoutId())) {
            return Optional.of(checkoutData(payment, null));
        }

        return checkoutGatewayResolver.find(payment.getProvider())
                .flatMap(gateway -> checkoutRequestRepository.findById(paymentId)
                        .filter(request -> isWithinRecoveryWindow(request, gateway.policy()))
                        .map(request -> checkoutData(payment, request.toProviderRequest())));
    }

    private void storeFirstRequest(PaymentAttemptEntity payment) {

        if (checkoutRequestRepository.existsById(payment.getId())) {
            return;
        }

        var policy = checkoutGatewayResolver.resolve(payment.getProvider()).policy();
        var request = policy.prepareRequest(payment.getId(), payment.getAmount(), payment.getCurrency());
        checkoutRequestRepository.save(new PaymentCheckoutRequestEntity(payment, request, clock.instant(), policy));
    }

    private boolean isWithinRecoveryWindow(PaymentCheckoutRequestEntity request, CheckoutProviderPolicy policy) {
        Instant now = clock.instant();
        return request.usesCurrentRequestFormat(policy) && !now.isBefore(request.getPreparedAt())
                && now.isBefore(request.getPreparedAt().plus(policy.recoveryWindow()));
    }

    private void validateRecoveryWindow(PaymentCheckoutRequestEntity request, PaymentProvider provider) {
        var policy = checkoutGatewayResolver.resolve(provider).policy();
        if (!isWithinRecoveryWindow(request, policy)) {
            throw new InvalidPaymentStateException("Checkout recovery requires manual provider confirmation.");
        }
    }

    private PaymentCheckoutData checkoutData(PaymentAttemptEntity payment, CheckoutProviderRequest request) {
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
