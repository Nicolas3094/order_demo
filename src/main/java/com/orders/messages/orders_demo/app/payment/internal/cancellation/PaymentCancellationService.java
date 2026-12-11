package com.orders.messages.orders_demo.app.payment.internal.cancellation;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptMapper;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;

@Service
// TODO: Usar gateways para la cancelacion, no proveedores especificos.
public class PaymentCancellationService {

    private final StripeClient stripeClient;
    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;

    public PaymentCancellationService(StripeClient stripeClient, PaymentAttemptRepository paymentAttemptRepository,
            PaymentAttemptTransitionService paymentAttemptTransitionService) {
        this.stripeClient = stripeClient;
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
    }

    public PaymentAttemptResponse cancelPayment(UUID orderId, UUID paymentId) {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Payment cancellation must run outside a database transaction.");
        }

        var paymentAttempt = findPaymentAttempt(orderId, paymentId);

        if (PaymentStatus.CANCELLED == paymentAttempt.getStatus()) {
            return PaymentAttemptMapper.toResponse(paymentAttempt);
        }

        validatePayment(paymentAttempt);

        try {
            var checkoutSession = stripeClient.v1()
                    .checkout()
                    .sessions()
                    .retrieve(paymentAttempt.getProviderCheckoutId());

            boolean isExpired = "expired".equals(checkoutSession.getStatus());

            if (!isExpired) {

                boolean isOpen = "open".equals(checkoutSession.getStatus());
                boolean isUnpaid = "unpaid".equals(checkoutSession.getPaymentStatus());

                if (!isOpen || !isUnpaid) {
                    throw new InvalidPaymentStateException("Closed payments cannot be cancelled.");
                }

                var expiredSession = stripeClient.v1()
                        .checkout()
                        .sessions()
                        .expire(paymentAttempt.getProviderCheckoutId());

                if (!"expired".equals(expiredSession.getStatus())) {
                    throw new InvalidPaymentStateException("Stripe checkout expiration could not be confirmed.");
                }
            }

        } catch (StripeException e) {
            throw new PaymentProviderException("Cannot cancel Stripe payment.", e);
        }

        return paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
    }

    private PaymentAttemptEntity findPaymentAttempt(UUID orderId, UUID paymentId) {
        PaymentAttemptEntity paymentAttempt = paymentAttemptRepository.findById(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (!orderId.equals(paymentAttempt.getOrderId())) {
            throw new PaymentNotFoundException();
        }

        return paymentAttempt;
    }

    private static void validatePayment(PaymentAttemptEntity paymentAttempt) {

        if (PaymentStatus.SUCCEEDED == paymentAttempt.getStatus()
                || PaymentStatus.FAILED == paymentAttempt.getStatus()) {
            throw new InvalidPaymentStateException("Closed payments cannot be cancelled.");
        }

        if (PaymentProvider.STRIPE != paymentAttempt.getProvider()) {
            throw new InvalidPaymentStateException("Payments are currently supported only for STRIPE.");
        }

        if (!StringUtils.hasText(paymentAttempt.getProviderCheckoutId())) {
            throw new InvalidPaymentStateException(
                    "Payment cancellation requires confirmation of the provider checkout.");
        }
    }

}
