package com.orders.messages.orders_demo.app.payment.internal.creation;

import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.customer.api.CustomerInternalApi;
import com.orders.messages.orders_demo.app.customer.api.CustomerResponse;
import com.orders.messages.orders_demo.app.customer.internal.CustomerStatus;
import com.orders.messages.orders_demo.app.order.api.OrderData;
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptMapper;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.product.api.ProductInternalApi;
import com.orders.messages.orders_demo.app.product.internal.exceptions.InsufficientStockException;

import jakarta.persistence.OptimisticLockException;

@Service
public class PaymentAttemptCreationService {

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final OrderInternalApi orderInternalApi;
    private final CustomerInternalApi customerInternalApi;
    private final ProductInternalApi productInternalApi;
    private final TransactionTemplate transactionTemplate;

    public PaymentAttemptCreationService(PaymentAttemptRepository paymentAttemptRepository,
            OrderInternalApi orderInternalApi, CustomerInternalApi customerInternalApi,
            ProductInternalApi productInternalApi, TransactionTemplate transactionTemplate) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.orderInternalApi = orderInternalApi;
        this.customerInternalApi = customerInternalApi;
        this.productInternalApi = productInternalApi;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Creates or reuses a local payment attempt using the supplied idempotency key.
     * A new attempt reserves stock, moves the order to {@code PAYMENT_IN_PROGRESS},
     * and starts in {@code CREATED}, all within the template's transaction.
     *
     * <p>
     * If a recoverable failure occurs and no caller-owned transaction remains active,
     * looks up an existing attempt after rollback. Returns that attempt only if it belongs
     * to the requested order; if none exists, rethrows the original failure. This recovery
     * reads the committed result without reserving stock again.
     * </p>
     *
     * @param orderId        order to pay
     * @param paymentRequest provider and idempotency key for the attempt
     * @return the created attempt or the existing attempt associated with the same order and key
     * @throws OrderNotFoundException       if a new attempt references a missing order
     * @throws InvalidOrderStateException   if the order cannot start payment and no attempt can be recovered
     * @throws InvalidPaymentStateException if the customer is blocked or the key belongs to another order
     * @throws InsufficientStockException   if stock cannot be reserved and no attempt can be recovered
     */
    public PaymentAttemptResponse createPaymentAttempt(UUID orderId, CreatePaymentAttemptRequest paymentRequest) {
        try {
            return transactionTemplate.execute(status -> createOrReusePaymentAttempt(orderId, paymentRequest));
        } catch (RuntimeException creationFailure) {
            // A caller-owned transaction cannot be recovered here: it must roll back as a
            // whole.
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    || !canLookUpExistingPaymentAfterFailure(creationFailure)) {
                throw creationFailure;
            }

            // execute has already completed the rollback; this lookup starts a valid
            // transaction.
            return transactionTemplate
                    .execute(status -> paymentAttemptRepository
                            .findByIdempotencyKey(paymentRequest.idempotencyKey())
                            .map(payment -> getExistingPaymentResponseForOrder(orderId, payment))
                            .orElseThrow(() -> creationFailure));
        }
    }

    /**
     * Looks up the key before validating or changing the order and stock.
     * An existing attempt is returned without repeating those effects. Otherwise validates
     * order and customer eligibility, reserves stock, changes the order state, and saves
     * an attempt with the order's current total.
     *
     * <p>
     * The caller supplies the transaction; this helper neither opens nor commits one.
     * Exceptions propagate so the caller can roll back all changes.
     * </p>
     *
     * @param orderId        order to pay
     * @param paymentRequest provider and idempotency key
     * @return the existing or newly saved payment response
     * @throws InvalidPaymentStateException if the key belongs to another order or the customer is blocked
     * @throws OrderNotFoundException       if the order for a new attempt does not exist
     * @throws InvalidOrderStateException   if the order cannot start payment
     * @throws InsufficientStockException   if any item cannot be reserved
     */
    private PaymentAttemptResponse createOrReusePaymentAttempt(
            UUID orderId, CreatePaymentAttemptRequest paymentRequest) {

        Optional<PaymentAttemptEntity> paymentOpt = paymentAttemptRepository.findByIdempotencyKey(
                paymentRequest.idempotencyKey());

        if (paymentOpt.isPresent()) {
            return getExistingPaymentResponseForOrder(orderId, paymentOpt.get());
        }

        OrderData orderData = orderInternalApi.getOrderDataForPayment(orderId);

        validateCustomerCanStartPayment(orderData.customerId());

        decreaseStock(orderId);

        orderInternalApi.markAsPaymentInProgress(orderId);

        return PaymentAttemptMapper.toResponse(paymentAttemptRepository
                .save(PaymentAttemptMapper.toEntity(
                        paymentRequest,
                        orderData.amountTotal(),
                        orderId)));
    }

    /**
     * Checks whether a creation failure permits a lookup for a concurrent result.
     * Accepts the idempotency-key constraint violation, optimistic locking conflicts,
     * insufficient stock, and invalid order states other than a missing order.
     *
     * <p>
     * A positive result does not prove that another payment exists. The caller must
     * complete rollback, perform the lookup, and validate the order association.
     * </p>
     *
     * @param creationFailure failure raised during creation or transaction completion
     * @return true if an existing-payment lookup may recover the request
     */
    private boolean canLookUpExistingPaymentAfterFailure(RuntimeException creationFailure) {

        if (creationFailure instanceof DataIntegrityViolationException) {
            Throwable cause = creationFailure;

            while (cause != null) {

                if (cause instanceof ConstraintViolationException constraintViolation
                        && "uk_idempotency_key".equals(constraintViolation.getConstraintName())) {
                    return true;
                }

                cause = cause.getCause();
            }

            return false;
        }

        return creationFailure instanceof OptimisticLockingFailureException
                || creationFailure instanceof OptimisticLockException
                || creationFailure instanceof InsufficientStockException
                || (creationFailure instanceof InvalidOrderStateException
                        && !(creationFailure instanceof OrderNotFoundException));
    }

    /**
     * Maps an existing attempt after verifying that it belongs to the requested order.
     * Does not modify the payment, order, or stock. It checks the order association,
     * not whether the provider matches the current creation request.
     *
     * @param orderId order expected by the caller
     * @param payment attempt found by idempotency key
     * @return the existing attempt's current response
     * @throws InvalidPaymentStateException if the attempt belongs to another order
     */
    private PaymentAttemptResponse getExistingPaymentResponseForOrder(UUID orderId, PaymentAttemptEntity payment) {
        if (!payment.getOrderId().equals(orderId)) {
            throw new InvalidPaymentStateException("Requested order ID is not equal to payment's order.");
        }
        return PaymentAttemptMapper.toResponse(payment);
    }

    /**
     * Loads the customer and rejects a blocked account independently of order state.
     * Does not validate resource ownership or email verification.
     *
     * @param customerId customer associated with the order
     * @throws InvalidPaymentStateException if the customer is blocked
     */
    private void validateCustomerCanStartPayment(UUID customerId) {
        CustomerResponse customer = customerInternalApi.getCustomer(customerId);

        if (CustomerStatus.BLOCKED.equals(customer.status())) {
            throw new InvalidPaymentStateException("Blocked customers cannot start payments.");
        }
    }

    /**
     * Reserves each order item's quantity through the product module.
     * The caller supplies the transaction so partial reservations can be rolled back.
     *
     * @param orderId order whose item quantities are reserved
     * @throws InsufficientStockException if an item has insufficient available stock
     */
    private void decreaseStock(UUID orderId) {
        balanceStock(orderId, productInternalApi::decreaseProductStock);
    }

    /**
     * Applies the supplied stock operation to every order item using its SKU and quantity.
     * Does not create a transaction or catch failures; an exception stops iteration and
     * propagates to the caller responsible for rolling back earlier item changes.
     *
     * @param orderId order whose items supply SKU and quantity
     * @param action  operation receiving an item's SKU and quantity
     */
    private void balanceStock(UUID orderId, BiConsumer<String, Long> action) {
        for (var orderItem : orderInternalApi.getAllOrderItemsFromOrder(orderId)) {
            action.accept(orderItem.sku(), orderItem.quantity());
        }
    }

}
