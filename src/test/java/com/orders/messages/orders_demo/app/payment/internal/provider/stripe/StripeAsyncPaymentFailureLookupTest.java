package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.failedAsyncEvent;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.signPayload;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookEvents;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.Event;
import com.stripe.model.StripeCollection;
import com.stripe.net.Webhook;
import com.stripe.param.EventListParams;
import com.stripe.service.EventService;
import com.stripe.service.V1Services;

@ExtendWith(MockitoExtension.class)
class StripeAsyncPaymentFailureLookupTest {
    private static final String CHECKOUT_ID = "cs_test_failure";
    private static final String INTENT_ID = "pi_test_failure";
    private static final String WEBHOOK_SECRET = "whsec_lookup_test";
    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private EventService eventService;
    private StripeAsyncPaymentFailureLookup asyncFailureLookup;

    @BeforeEach
    void setUp() {
        asyncFailureLookup = new StripeAsyncPaymentFailureLookup(stripeClient);
        when(stripeClient.v1()).thenReturn(stripeV1Services);
        when(stripeV1Services.events()).thenReturn(eventService);
    }

    @Test
    void hasConfirmedAsyncFailure_WhenMatchingEventExists_ShouldConfirmFailureWithTypeFilter() throws Exception {
        var failureEvent = failedEvent("evt_match", CHECKOUT_ID, INTENT_ID);
        var expectedParams = EventListParams.builder()
                .setType(StripeWebhookEvents.CHECKOUT_ASYNC_PAYMENT_FAILED.toString())
                .setLimit(100L)
                .build();
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(failureEvent), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isTrue();
        verify(eventService).list(expectedParams);
    }

    @ParameterizedTest
    @CsvSource({ "cs_another,pi_test_failure", "cs_test_failure,pi_another" })
    void hasConfirmedAsyncFailure_WhenCheckoutOrIntentDoesNotMatch_ShouldNotConfirm(
            String checkoutId, String intentId) throws Exception {
        var failureEvent = failedEvent("evt_other", checkoutId, intentId);
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(failureEvent), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
    }

    @Test
    void hasConfirmedAsyncFailure_WhenEventTypeIsDifferent_ShouldNotConfirm() throws Exception {
        var failureEvent = failedEvent("evt_other_type", CHECKOUT_ID, INTENT_ID);
        failureEvent.setType("payment_intent.payment_failed");
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(failureEvent), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
    }

    @Test
    void hasConfirmedAsyncFailure_WhenEventVersionCannotBeRead_ShouldNotConfirm() throws Exception {
        var webhookEvent = failedAsyncEvent(UUID.randomUUID(), CHECKOUT_ID);
        webhookEvent.put("api_version", "2017-01-27");
        var failureEvent = parseEvent(webhookEvent);
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(failureEvent), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
    }

    @Test
    void hasConfirmedAsyncFailure_WhenObjectIsNotCheckoutSession_ShouldNotConfirm() throws Exception {
        var webhookEvent = failedAsyncEvent(UUID.randomUUID(), CHECKOUT_ID);
        ObjectNode eventData = (ObjectNode) webhookEvent.at("/data/object");
        eventData.put("object", "payment_intent");
        var failureEvent = parseEvent(webhookEvent);
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(failureEvent), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
    }

    @ParameterizedTest
    @CsvSource({ "open,unpaid", "complete,paid", "expired,unpaid" })
    void hasConfirmedAsyncFailure_WhenEventSessionStateDoesNotMatchFailure_ShouldNotConfirm(
            String checkoutStatus, String paymentStatus) throws Exception {
        var webhookEvent = failedAsyncEvent(UUID.randomUUID(), CHECKOUT_ID);
        ObjectNode eventData = (ObjectNode) webhookEvent.at("/data/object");
        eventData.put("payment_intent", INTENT_ID);
        eventData.put("status", checkoutStatus);
        eventData.put("payment_status", paymentStatus);
        var failureEvent = parseEvent(webhookEvent);
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(failureEvent), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
    }

    @Test
    void hasConfirmedAsyncFailure_WhenNoEventsExist_ShouldStopWithoutConfirming() throws Exception {
        when(eventService.list(any(EventListParams.class))).thenReturn(eventPage(List.of(), false));

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
        verify(eventService).list(any(EventListParams.class));
    }

    @Test
    void hasConfirmedAsyncFailure_WhenMatchIsOnSecondPage_ShouldAdvanceEventCursor() throws Exception {
        var firstPage = eventPage(List.of(failedEvent("evt_first_page", "cs_another", INTENT_ID)), true);
        var secondPage = eventPage(List.of(failedEvent("evt_match", CHECKOUT_ID, INTENT_ID)), false);
        when(eventService.list(any(EventListParams.class))).thenReturn(firstPage, secondPage);

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isTrue();
        var requestOrder = inOrder(eventService);
        requestOrder.verify(eventService).list(EventListParams.builder()
                .setType(StripeWebhookEvents.CHECKOUT_ASYNC_PAYMENT_FAILED.toString())
                .setLimit(100L)
                .build());
        requestOrder.verify(eventService).list(EventListParams.builder()
                .setType(StripeWebhookEvents.CHECKOUT_ASYNC_PAYMENT_FAILED.toString())
                .setLimit(100L)
                .setStartingAfter("evt_first_page")
                .build());
    }

    @Test
    void hasConfirmedAsyncFailure_WhenPageLimitIsReached_ShouldStopWithoutConfirming() throws Exception {
        var firstPage = eventPage(List.of(failedEvent("evt_1", "cs_another", INTENT_ID)), true);
        var secondPage = eventPage(List.of(failedEvent("evt_2", "cs_another", INTENT_ID)), true);
        var thirdPage = eventPage(List.of(failedEvent("evt_3", "cs_another", INTENT_ID)), true);
        var fourthPage = eventPage(List.of(failedEvent("evt_4", "cs_another", INTENT_ID)), true);
        var fifthPage = eventPage(List.of(failedEvent("evt_5", "cs_another", INTENT_ID)), true);
        when(eventService.list(any(EventListParams.class))).thenReturn(firstPage, secondPage, thirdPage, fourthPage,
                fifthPage);

        boolean failureConfirmed = asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID);

        assertThat(failureConfirmed).isFalse();
        verify(eventService, times(5)).list(any(EventListParams.class));
    }

    @Test
    void hasConfirmedAsyncFailure_WhenProviderLookupFails_ShouldPropagateOriginalFailure() throws Exception {
        var connectionFailure = new ApiConnectionException("Event API unavailable.");
        when(eventService.list(any(EventListParams.class))).thenThrow(connectionFailure);

        Throwable lookupFailure = catchThrowable(
                () -> asyncFailureLookup.hasConfirmedAsyncFailure(CHECKOUT_ID, INTENT_ID));

        assertThat(lookupFailure).isSameAs(connectionFailure);
    }

    private Event failedEvent(String eventId, String checkoutId, String paymentIntentId) throws Exception {
        var webhookEvent = failedAsyncEvent(UUID.randomUUID(), checkoutId);
        webhookEvent.put("id", eventId);
        ObjectNode eventData = (ObjectNode) webhookEvent.at("/data/object");
        eventData.put("payment_intent", paymentIntentId);
        return parseEvent(webhookEvent);
    }

    private Event parseEvent(ObjectNode webhookEvent) throws Exception {
        String payload = webhookEvent.toString();
        return Webhook.constructEvent(payload, signPayload(payload, WEBHOOK_SECRET), WEBHOOK_SECRET);
    }

    private StripeCollection<Event> eventPage(List<Event> events, boolean hasMore) {
        var eventPage = new StripeCollection<Event>();
        eventPage.setData(events);
        eventPage.setHasMore(hasMore);
        return eventPage;
    }
}
