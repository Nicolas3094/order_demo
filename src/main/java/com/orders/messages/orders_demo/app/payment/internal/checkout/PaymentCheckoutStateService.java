package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

/** Owns short local checkout transactions; no external provider is called while a row is locked. */
@Service
public class PaymentCheckoutStateService {
    private final PaymentAttemptRepository paymentRepository;
    private final PaymentAttemptTransitionService paymentTransitionService;

    public PaymentCheckoutStateService(PaymentAttemptRepository paymentRepository,
            PaymentAttemptTransitionService paymentTransitionService) {
        this.paymentRepository = paymentRepository;
        this.paymentTransitionService = paymentTransitionService;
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

            paymentTransitionService.startProcessing(orderId, paymentId);

        } else if (PaymentStatus.PROCESSING != payment.getStatus()) {

            throw new InvalidPaymentStateException("Only created or processing payments can open checkout.");
        }

        return new PaymentCheckoutData(
                payment.getId(),
                payment.getProvider(),
                payment.getAmount(),
                payment.getCurrency(),
                payment.getProviderCheckoutId(),
                payment.getCheckoutUrl());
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
