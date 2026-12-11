package com.orders.messages.orders_demo.app.payment.internal.cancellation;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptMapper;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

@Service
public class PaymentCancellationService {

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;
    private final CancelProviderGatewayResolver cancelProviderGatewayResolver;

    public PaymentCancellationService(PaymentAttemptRepository paymentAttemptRepository,
            PaymentAttemptTransitionService paymentAttemptTransitionService,
            CancelProviderGatewayResolver cancelProviderGatewayResolver) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
        this.cancelProviderGatewayResolver = cancelProviderGatewayResolver;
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

        var gateway = cancelProviderGatewayResolver.resolve(paymentAttempt.getProvider());

        gateway.cancelRequest(new CancelProviderRequest(paymentId, paymentAttempt.getProviderCheckoutId()));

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

        if (!StringUtils.hasText(paymentAttempt.getProviderCheckoutId())) {
            throw new InvalidPaymentStateException(
                    "Payment cancellation requires confirmation of the provider checkout.");
        }
    }

}
