package com.orders.messages.orders_demo.app.payment.internal.expiration;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptMapper;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

/**
 * Provides payment queries and delegates creation and state transitions to their services.
 * Creation and transition services own their transaction boundaries.
 * No external payment provider is contacted by this facade.
 */
@Service
public class PaymentAttemptService {

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final PaymentAttemptCreationService paymentAttemptCreationService;
    private final PaymentAttemptTransitionService paymentAttemptTransitionService;

    /**
     * Creates the facade for payment queries, creation, and state transitions.
     *
     * @param paymentAttemptRepository        payment queries
     * @param orderInternalApi                order existence validation
     * @param paymentAttemptCreationService   creation, stock reservation, and idempotency recovery
     * @param paymentAttemptTransitionService payment transitions and notification recovery
     */
    public PaymentAttemptService(
            PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi,
            PaymentAttemptCreationService paymentAttemptCreationService,
            PaymentAttemptTransitionService paymentAttemptTransitionService) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.paymentAttemptCreationService = paymentAttemptCreationService;
        this.paymentAttemptTransitionService = paymentAttemptTransitionService;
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
     * Delegates idempotent attempt creation and stock reservation to the creation service.
     * That service owns the transaction and recovery after creation conflicts; this facade
     * adds no transaction boundary or additional effects.
     *
     * @param orderId        order to pay
     * @param paymentRequest provider and idempotency key
     * @return the new attempt or an existing attempt for the same order and key
     * @see PaymentAttemptCreationService#createPaymentAttempt(UUID, CreatePaymentAttemptRequest)
     */
    public PaymentAttemptResponse createPaymentAttempt(UUID orderId, CreatePaymentAttemptRequest paymentRequest) {
        return paymentAttemptCreationService.createPaymentAttempt(orderId, paymentRequest);
    }

    /**
     * Delegates the transition from CREATED to PROCESSING to the transition service.
     * That service validates the deadline, order, and customer within its transaction.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt to start
     * @return the updated payment response
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     * @see PaymentAttemptTransitionService#startProcessing(UUID, UUID)
     */
    public PaymentAttemptResponse startProcessing(UUID orderId, UUID paymentId) {
        return paymentAttemptTransitionService.startProcessing(orderId, paymentId);
    }

    /**
     * Delegates success recording and the order's paid transition.
     * The transition service handles the transaction, reference validation, and recovery
     * of equivalent concurrent notifications without repeating their effects.
     *
     * @param orderId     expected owner order
     * @param paymentId   attempt receiving the success notification
     * @param providerRef reference identifying the successful payment at the provider
     * @return the successful payment response
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     * @see PaymentAttemptTransitionService#markAsSucceeded(UUID, UUID, String)
     */
    public PaymentAttemptResponse markAsSucceeded(UUID orderId, UUID paymentId, String providerRef) {
        return paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, providerRef);
    }

    /**
     * Delegates failure recording, stock restoration, and the order's return to pending payment.
     * The transition service applies these effects atomically and recognizes repeated
     * notifications only when their recorded failure details match.
     *
     * @param orderId      expected owner order
     * @param paymentId    attempt receiving the failure notification
     * @param code         provider failure code
     * @param errorMessage provider failure description
     * @return the failed payment response
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     * @see PaymentAttemptTransitionService#markAsFailed(UUID, UUID, Integer, String)
     */
    public PaymentAttemptResponse markAsFailed(UUID orderId, UUID paymentId, Integer code, String errorMessage) {
        return paymentAttemptTransitionService.markAsFailed(orderId, paymentId, code, errorMessage);
    }

    /**
     * Delegates local cancellation, stock restoration, and the order's return to pending payment.
     * The transition service owns the transaction. This does not request or confirm
     * cancellation of a charge at an external provider.
     *
     * @param orderId   expected owner order
     * @param paymentId attempt to cancel
     * @return the cancelled payment response
     * @throws PaymentNotFoundException if the attempt is missing or belongs to another order
     * @see PaymentAttemptTransitionService#markAsCancelled(UUID, UUID)
     */
    public PaymentAttemptResponse markAsCancelled(UUID orderId, UUID paymentId) {
        return paymentAttemptTransitionService.markAsCancelled(orderId, paymentId);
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
