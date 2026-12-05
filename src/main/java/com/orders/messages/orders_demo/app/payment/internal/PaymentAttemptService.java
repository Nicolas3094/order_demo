package com.orders.messages.orders_demo.app.payment.internal;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentRefundResponse;
import com.orders.messages.orders_demo.app.payment.internal.checkout.PaymentCheckoutService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundService;
import com.stripe.exception.StripeException;

/**
 * Provides payment attempt queries and delegates checkout initialization to
 * {@link PaymentCheckoutService}. Checkout may contact Stripe; its coordinator owns
 * the local transaction boundaries and performs the remote request outside them.
 * Callers are responsible for authorization and email verification where required.
 */
@Service
public class PaymentAttemptService {

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final PaymentCheckoutService paymentCheckoutService;
    private final PaymentRefundService paymentRefundService;

    /**
     * Creates the service for payment queries, checkout and refunds.
     *
     * @param paymentAttemptRepository payment attempt queries
     * @param orderInternalApi         order existence validation
     * @param paymentCheckoutService   local payment preparation and provider checkout coordination
     * @param paymentRefundService     local refund preparation and provider refund coordination
     */
    public PaymentAttemptService(
            PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi,
            PaymentCheckoutService paymentCheckoutService,
            PaymentRefundService paymentRefundService) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.paymentCheckoutService = paymentCheckoutService;
        this.paymentRefundService = paymentRefundService;
    }

    /**
     * Creates or reuses a payment attempt and returns its persisted checkout association.
     * The coordinator prepares the local payment, requests a Stripe session when needed,
     * and stores the association before returning. This method adds no transaction boundary.
     *
     * <p>
     * A provider error does not prove that no remote session was created. The current
     * implementation translates Stripe failures into {@link PaymentProviderException}
     * without cancelling the local attempt or restoring stock.
     * </p>
     *
     * @param orderId        order to pay; the caller must verify ownership and email verification
     * @param paymentRequest provider and idempotency key used to create or reuse the attempt
     * @return the persisted checkout identifier and URL for the payment attempt
     * @throws PaymentProviderException if the provider or payment state is incompatible, or Stripe reports an error
     * @throws IllegalStateException    if checkout runs inside an existing database transaction
     * @see PaymentCheckoutService#createCheckout(UUID, CreatePaymentAttemptRequest)
     */
    public PaymentCheckoutResponse initializeCheckout(UUID orderId, CreatePaymentAttemptRequest paymentRequest) {
        try {
            return paymentCheckoutService.createCheckout(orderId, paymentRequest);
        } catch (StripeException e) {
            throw new PaymentProviderException(
                    "Payment checkout could not be initialized. Retry with the same idempotency key.", e);
        }
    }

    /**
     * Returns all payment attempts for an existing order.
     *
     * @param orderId order whose attempts are requested
     * @return the order's attempts, or an empty list when it has none
     * @throws OrderNotFoundException if the order does not exist
     */
    public List<PaymentAttemptResponse> getAllPayments(UUID orderId) {
        orderInternalApi.validateOrderExists(orderId);

        return paymentAttemptRepository.findByOrderId(orderId).stream()
                .map(PaymentAttemptMapper::toResponse)
                .toList();
    }

    /**
     * Returns an attempt only when it belongs to the requested order.
     *
     * @param orderId   expected owner order
     * @param paymentId requested attempt
     * @return the matching payment response
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     */
    public PaymentAttemptResponse getPaymentAttempt(UUID orderId, UUID paymentId) {
        return PaymentAttemptMapper.toResponse(findPaymentAttempt(orderId, paymentId));
    }

    /**
     * Delegates a full refund to the refund coordinator.
     * The caller must have permission to request refunds. This method opens no transaction.
     *
     * @param orderId   order associated with the payment
     * @param paymentId payment to refund
     * @return the new or existing refund with its stored status
     */
    public PaymentRefundResponse requestRefund(UUID orderId, UUID paymentId) {
        return paymentRefundService.initializeRefund(orderId, paymentId);
    }

    /**
     * Loads an attempt and checks its order association.
     * Uses the same exception for a missing attempt and an attempt owned by another order.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt to load
     * @return the matching payment entity
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     */
    private PaymentAttemptEntity findPaymentAttempt(UUID orderId, UUID paymentId) {
        PaymentAttemptEntity paymentAttempt = paymentAttemptRepository.findById(paymentId)
                .orElseThrow(PaymentNotFoundException::new);

        if (!orderId.equals(paymentAttempt.getOrderId())) {
            throw new PaymentNotFoundException();
        }

        return paymentAttempt;
    }

}
