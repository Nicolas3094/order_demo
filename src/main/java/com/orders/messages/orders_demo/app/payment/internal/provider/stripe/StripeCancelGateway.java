package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderRequest;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;

@Component
public class StripeCancelGateway implements CancelProviderGateway {
    private final StripeClient stripeClient;

    public StripeCancelGateway(StripeClient stripeClient) {
        this.stripeClient = stripeClient;
    }

    @Override
    public PaymentProvider provider() {
        return PaymentProvider.STRIPE;
    }

    @Override
    public void cancelRequest(CancelProviderRequest cancelRequest) {
        String providerCheckoutId = cancelRequest.providerCheckoutId();

        try {
            var checkoutSession = stripeClient.v1()
                    .checkout()
                    .sessions()
                    .retrieve(providerCheckoutId);

            if (!providerCheckoutId.equals(checkoutSession.getId())) {
                throw new InvalidPaymentStateException(
                        "Provider checkout ID does not match the requested session.");
            }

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
                        .expire(providerCheckoutId);

                if (!providerCheckoutId.equals(expiredSession.getId())) {
                    throw new InvalidPaymentStateException(
                            "Provider checkout ID does not match the requested session.");
                }
                if (!"expired".equals(expiredSession.getStatus())) {
                    throw new InvalidPaymentStateException("Stripe checkout expiration could not be confirmed.");
                }

            }
        } catch (StripeException e) {
            throw new PaymentProviderException("Cannot cancel Stripe payment.", e);
        }

    }

}
