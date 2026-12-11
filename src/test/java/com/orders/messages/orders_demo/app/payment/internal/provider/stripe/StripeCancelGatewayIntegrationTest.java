package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderRequest;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.InvalidRequestException;

@SpringJUnitConfig(classes = { StripeHttpTestConfiguration.class, StripeCancelGateway.class })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StripeCancelGatewayIntegrationTest {
    private static final String CHECKOUT_ID = "cs_cancel_gateway";
    private static final String SESSION_PATH = "/v1/checkout/sessions/" + CHECKOUT_ID;
    @Autowired
    private StripeHttpStub stripeStub;
    @Autowired
    private StripeCancelGateway stripeCancelGateway;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private CancelProviderRequest cancelRequest;

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        cancelRequest = new CancelProviderRequest(UUID.randomUUID(), CHECKOUT_ID);
    }

    @Test
    void shouldRetrieveAndExpireOpenUnpaidSessionWithRealStripeSdk() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(CHECKOUT_ID, "open", "unpaid"));
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 200, sessionPayload(CHECKOUT_ID, "expired", "unpaid"));

        stripeCancelGateway.cancelRequest(cancelRequest);

        var lookupRequest = stripeStub.awaitRequest();
        assertThat(lookupRequest.method()).isEqualTo("GET");
        assertThat(lookupRequest.path()).isEqualTo(SESSION_PATH);
        assertThat(lookupRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        var expirationRequest = stripeStub.awaitRequest();
        assertThat(expirationRequest.method()).isEqualTo("POST");
        assertThat(expirationRequest.path()).isEqualTo(SESSION_PATH + "/expire");
        assertThat(expirationRequest.form()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldAcceptAlreadyExpiredSessionWithoutAnotherExpirationRequest() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(CHECKOUT_ID, "expired", "unpaid"));

        stripeCancelGateway.cancelRequest(cancelRequest);

        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({ "open,paid", "open,no_payment_required", "complete,paid", "complete,unpaid", "unknown,unpaid" })
    void shouldRejectNonCancelableSessionWithoutSendingExpiration(String sessionStatus, String paymentStatus) {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(CHECKOUT_ID, sessionStatus, paymentStatus));

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        assertOnlyLookupWasSent();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "cs_other" })
    void shouldRejectMissingOrDifferentLookupReferenceBeforeSendingExpiration(String returnedCheckoutId) {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(returnedCheckoutId, "expired", "unpaid"));

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider checkout ID does not match the requested session.");
        assertOnlyLookupWasSent();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "cs_other" })
    void shouldRejectMissingOrDifferentExpirationReference(String returnedCheckoutId) throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(CHECKOUT_ID, "open", "unpaid"));
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 200, sessionPayload(returnedCheckoutId, "expired", "unpaid"));

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Provider checkout ID does not match the requested session.");
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("POST");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = { "open", "complete", "unknown" })
    void shouldRejectUnconfirmedExpirationStatus(String returnedStatus) {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(CHECKOUT_ID, "open", "unpaid"));
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 200, sessionPayload(CHECKOUT_ID, returnedStatus, "unpaid"));

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Stripe checkout expiration could not be confirmed.");
    }

    @Test
    void shouldPreserveLookupApiFailureWithoutSendingExpiration() {
        stripeStub.respondTo("GET", SESSION_PATH, 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Unavailable\"}}");

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.").hasCauseInstanceOf(ApiException.class);
        assertOnlyLookupWasSent();
    }

    @Test
    void shouldPreserveStripeRejectionWhenExpirationLosesRaceWithPayment() throws Exception {
        stripeStub.respondTo("GET", SESSION_PATH, 200, sessionPayload(CHECKOUT_ID, "open", "unpaid"));
        stripeStub.respondTo("POST", SESSION_PATH + "/expire", 400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Session is no longer open\"}}");

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.").hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("POST");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPreserveConnectionFailureWithoutInventingCancellation() {
        stripeStub.disconnectOn("GET", SESSION_PATH);

        Throwable cancellationFailure = catchThrowable(() -> stripeCancelGateway.cancelRequest(cancelRequest));

        assertThat(cancellationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot cancel Stripe payment.").hasCauseInstanceOf(ApiConnectionException.class);
        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest ->
                assertThat(stripeRequest.method()).isEqualTo("GET"));
    }

    private String sessionPayload(String sessionId, String status, String paymentStatus) {
        var sessionPayload = objectMapper.createObjectNode();
        sessionPayload.put("id", sessionId);
        sessionPayload.put("object", "checkout.session");
        sessionPayload.put("status", status);
        sessionPayload.put("payment_status", paymentStatus);
        return sessionPayload.toString();
    }

    private void assertOnlyLookupWasSent() {
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo(SESSION_PATH);
        });
    }
}
