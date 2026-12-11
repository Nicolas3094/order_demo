package com.orders.messages.orders_demo.app.payment.internal.checkout;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderGatewayResolver;

/** Recovers a missing checkout association without creating another local attempt or reserving stock again. */
@Service
public class PaymentCheckoutRecoveryService {
    private final PaymentCheckoutStateService checkoutStateService;
    private final CheckoutProviderGatewayResolver checkoutGatewayResolver;

    public PaymentCheckoutRecoveryService(PaymentCheckoutStateService checkoutStateService,
            CheckoutProviderGatewayResolver checkoutGatewayResolver) {
        this.checkoutStateService = checkoutStateService;
        this.checkoutGatewayResolver = checkoutGatewayResolver;
    }

    /**
     * Repeats the saved provider request with the same idempotency key and stores its response.
     * The read transaction ends before the remote call. Association uses another short transaction.
     * Old attempts or attempts without a saved request are left unchanged for manual confirmation.
     *
     * @param orderId   expected order
     * @param paymentId local attempt to recover
     * @return the saved checkout, or empty when automatic recovery is not safe
     * @throws IllegalStateException    if called inside a database transaction
     * @throws PaymentProviderException if the provider request fails
     */
    public Optional<PaymentCheckoutResponse> recoverCheckout(UUID orderId, UUID paymentId) {

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Checkout recovery must run outside a database transaction.");
        }

        var recoverableCheckout = checkoutStateService.findRecoverableCheckout(orderId, paymentId);

        if (recoverableCheckout.isEmpty()) {
            return Optional.empty();
        }

        var checkoutData = recoverableCheckout.get();

        if (checkoutData.providerCheckoutId() != null) {
            return Optional.of(new PaymentCheckoutResponse(
                    paymentId,
                    checkoutData.provider(),
                    checkoutData.providerCheckoutId(),
                    checkoutData.checkoutUrl()));
        }

        var gateway = checkoutGatewayResolver.resolve(checkoutData.provider());
        var recoveredCheckout = gateway.createCheckout(checkoutData.checkoutRequest());
        return Optional.of(checkoutStateService.associateCheckout(
                orderId, paymentId, checkoutData.provider(), recoveredCheckout.providerCheckoutId(), recoveredCheckout.checkoutUrl()));
    }
}
