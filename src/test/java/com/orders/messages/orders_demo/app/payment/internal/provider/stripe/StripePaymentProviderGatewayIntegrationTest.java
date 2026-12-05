package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.failedAsyncEvent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderOutcome;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProviderResult;
import com.stripe.StripeClient;
import com.stripe.exception.ApiException;

/** Verifies real SDK requests and Stripe JSON parsing against a local server, without external credentials. */
@SpringJUnitConfig(StripeHttpTestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StripePaymentProviderGatewayIntegrationTest {
    private static final String CHECKOUT_ID = "cs_test_lookup";
    private static final String PAYMENT_INTENT_ID = "pi_test_lookup";
    private static final String SESSION_PATH = "/v1/checkout/sessions/" + CHECKOUT_ID;
    private static final String INTENT_PATH = "/v1/payment_intents/" + PAYMENT_INTENT_ID;
    private StripePaymentProviderGateway stripePaymentProviderGateway;
    private PaymentProviderLookup paymentLookup;
    @Autowired
    private StripeHttpStub stripeStub;
    @Autowired
    private StripeClient stripeClient;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        stripeStub.respondTo("GET", "/v1/events", 200,
                "{\"object\":\"list\",\"data\":[],\"has_more\":false,\"url\":\"/v1/events\"}");
        stripeStub.respondTo("GET", INTENT_PATH, 200, """
                {"id":"pi_test_lookup","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":24600,"currency":"mxn"}
                """);
        stripePaymentProviderGateway = new StripePaymentProviderGateway(stripeClient, new StripeAmountConverter(),
                new StripeAsyncPaymentFailureLookup(stripeClient));
        paymentLookup = new PaymentProviderLookup(PaymentProvider.STRIPE, CHECKOUT_ID, null,
                new BigDecimal("246.00"), Currency.MXN);
    }

    @Test
    void shouldReadCompletedSessionAndSucceededIntentThroughSdkAndConfirmMatchingPayment() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult).isEqualTo(new PaymentProviderResult(
                PaymentProviderOutcome.SUCCEEDED, PAYMENT_INTENT_ID, null, null));
        var checkoutRequest = stripeStub.awaitRequest();
        assertThat(checkoutRequest.method()).isEqualTo("GET");
        assertThat(checkoutRequest.path()).isEqualTo(SESSION_PATH);
        assertThat(checkoutRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(checkoutRequest.idempotencyKey()).isNull();
        var paymentIntentRequest = stripeStub.awaitRequest();
        assertThat(paymentIntentRequest.method()).isEqualTo("GET");
        assertThat(paymentIntentRequest.path()).isEqualTo(INTENT_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldConfirmExpiredCheckoutWithoutRequestingPaymentIntent() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("expired", "unpaid"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.CANCELLED);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepOpenCheckoutPendingWithoutCreatingOrExpiringAnything() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("open", "unpaid"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
        var checkoutRequest = stripeStub.awaitRequest();
        assertThat(checkoutRequest.method()).isEqualTo("GET");
        assertThat(checkoutRequest.path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepCompletedCheckoutUnknownWhenReceivedAmountDoesNotMatch() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, """
                {"id":"pi_test_lookup","object":"payment_intent","status":"succeeded",
                 "amount":24600,"amount_received":24500,"currency":"mxn"}
                """);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.UNKNOWN);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(INTENT_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepCompletedCheckoutPendingWhenIntentIsStillProcessing() {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, """
                {"id":"pi_test_lookup","object":"payment_intent","status":"processing",
                 "amount":24600,"amount_received":0,"currency":"mxn"}
                """);

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
    }

    @Test
    void shouldPreserveStripeErrorWhenSessionLookupFailsWithoutRetrying() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 500, providerError());

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPreserveStripeErrorWhenIntentLookupFailsWithoutConfirmingSuccess() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "paid"));
        stripeStub.respondTo("GET", INTENT_PATH, 500, providerError());

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiException.class);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(INTENT_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReadFailureEventsThroughSdkAndConfirmMatchingAsyncFailure() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        stripeStub.respondTo("GET", "/v1/events", 200, failedEventList(CHECKOUT_ID, PAYMENT_INTENT_ID));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult).isEqualTo(new PaymentProviderResult(
                PaymentProviderOutcome.FAILED, null, 402, "Stripe asynchronous payment failed."));
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(INTENT_PATH);
        var eventsRequest = stripeStub.awaitRequest();
        assertThat(eventsRequest.method()).isEqualTo("GET");
        assertThat(eventsRequest.path()).isEqualTo("/v1/events");
        assertThat(eventsRequest.queryParameters()).containsEntry("type", "checkout.session.async_payment_failed")
                .containsEntry("limit", "100");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldKeepReservationWhenFailureEventBelongsToAnotherIntent() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        stripeStub.respondTo("GET", "/v1/events", 200, failedEventList(CHECKOUT_ID, "pi_another_intent"));

        var providerResult = stripePaymentProviderGateway.lookupPayment(paymentLookup);

        assertThat(providerResult.outcome()).isEqualTo(PaymentProviderOutcome.PENDING);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(SESSION_PATH);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(INTENT_PATH);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo("/v1/events");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPreserveEventApiErrorWithoutReturningConfirmedFailure() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, checkoutResponse("complete", "unpaid"));
        stripeStub.respondTo("GET", INTENT_PATH, 200, failedIntentResponse());
        stripeStub.respondTo("GET", "/v1/events", 500, providerError());

        Throwable lookupFailure = catchThrowable(() -> stripePaymentProviderGateway.lookupPayment(paymentLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class).hasCauseInstanceOf(ApiException.class);
    }

    private String failedIntentResponse() {
        return """
                {"id":"pi_test_lookup","object":"payment_intent","status":"requires_payment_method",
                 "amount":24600,"amount_received":0,"currency":"mxn"}
                """;
    }

    private String failedEventList(String checkoutId, String intentId) throws Exception {
        var failureEvent = failedAsyncEvent(UUID.randomUUID(), checkoutId);
        ObjectNode checkoutData = (ObjectNode) failureEvent.at("/data/object");
        checkoutData.put("payment_intent", intentId);
        return "{\"object\":\"list\",\"data\":[%s],\"has_more\":false,\"url\":\"/v1/events\"}"
                .formatted(failureEvent.toString());
    }

    private String checkoutResponse(String checkoutStatus, String paymentStatus) {
        return """
                {"id":"cs_test_lookup","object":"checkout.session","status":"%s",
                 "payment_status":"%s","payment_intent":"pi_test_lookup"}
                """.formatted(checkoutStatus, paymentStatus);
    }

    private String providerError() {
        return """
                {"error":{"type":"api_error","message":"Stripe temporarily unavailable."}}
                """;
    }

}
