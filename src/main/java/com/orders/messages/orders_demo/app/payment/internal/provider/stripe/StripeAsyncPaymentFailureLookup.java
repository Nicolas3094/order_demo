package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookEvents;
import com.stripe.StripeClient;
import com.stripe.exception.StripeException;
import com.stripe.model.Event;
import com.stripe.model.checkout.Session;
import com.stripe.param.EventListParams;

/** Reads recent Stripe events to confirm a failed asynchronous checkout. It never changes payments. */
@Component
public class StripeAsyncPaymentFailureLookup {
    private static final int MAX_EVENT_PAGES = 5;
    private static final long EVENTS_PER_PAGE = 100;
    private final StripeClient stripeClient;

    public StripeAsyncPaymentFailureLookup(StripeClient stripeClient) {
        this.stripeClient = stripeClient;
    }

    /**
     * Looks for a failure event matching both the checkout and its PaymentIntent.
     * Reads at most five pages of 100 events. Stripe only keeps recent events, so a missing
     * match does not prove that the payment succeeded or failed. The caller must keep its reservation.
     *
     * @param checkoutId      stored checkout session ID
     * @param paymentIntentId intent linked to that session
     * @return true only when a matching, readable failure event is found
     * @throws StripeException if the event API cannot be queried
     */
    public boolean hasConfirmedAsyncFailure(String checkoutId, String paymentIntentId) throws StripeException {
        String afterEventId = null;
        for (int pageNumber = 0; pageNumber < MAX_EVENT_PAGES; pageNumber++) {
            var eventListParams = EventListParams.builder()
                    .setType(StripeWebhookEvents.CHECKOUT_ASYNC_PAYMENT_FAILED.toString())
                    .setLimit(EVENTS_PER_PAGE)
                    .setStartingAfter(afterEventId)
                    .build();
            var events = stripeClient.v1().events().list(eventListParams);
            if (events == null || events.getData() == null || events.getData().isEmpty()) {
                return false;
            }
            for (Event event : events.getData()) {
                if (matchesFailedCheckout(event, checkoutId, paymentIntentId)) {
                    return true;
                }
            }
            if (!Boolean.TRUE.equals(events.getHasMore())) {
                return false;
            }
            String lastEventId = events.getData().getLast().getId();
            if (!StringUtils.hasText(lastEventId) || lastEventId.equals(afterEventId)) {
                return false;
            }
            afterEventId = lastEventId;
        }
        return false;
    }

    private boolean matchesFailedCheckout(Event event, String checkoutId, String paymentIntentId) {
        if (event == null || !StripeWebhookEvents.CHECKOUT_ASYNC_PAYMENT_FAILED.compareName(event.getType())) {
            return false;
        }
        return event.getDataObjectDeserializer().getObject()
                .filter(Session.class::isInstance)
                .map(Session.class::cast)
                .filter(session -> checkoutId.equals(session.getId()))
                .filter(session -> paymentIntentId.equals(session.getPaymentIntent()))
                .filter(session -> "complete".equals(session.getStatus()))
                .filter(session -> "unpaid".equals(session.getPaymentStatus()))
                .isPresent();
    }
}
