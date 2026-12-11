package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderLookup;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.InvalidRequestException;

@SpringJUnitConfig(classes = {
        StripeHttpTestConfiguration.class,
        StripeAmountConverter.class,
        StripeRefundProviderGateway.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StripeRefundProviderGatewayIntegrationTest {
    private static final String PROVIDER_REFUND_ID = "re_gateway_lookup";
    private static final String PAYMENT_INTENT_ID = "pi_original_payment";
    private static final String REFUND_PATH = "/v1/refunds/" + PROVIDER_REFUND_ID;

    @Autowired
    private StripeHttpStub stripeStub;
    @Autowired
    private StripeRefundProviderGateway stripeRefundProviderGateway;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        stripeStub.reset();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void shouldQueryExistingRefundAndReturnProviderIndependentResult(RefundStatus refundStatus) throws Exception {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.put("status", refundStatus.getName());
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(refundStatus);
        assertThat(refundResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(refundResult.providerPaymentRef()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundResult.amount()).isEqualTo(new BigDecimal("246.00"));
        assertThat(refundResult.currency()).isEqualTo(Currency.MXN);
        assertThat(refundResult.failureReason()).isEqualTo("declined");
        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("GET");
        assertThat(stripeRequest.path()).isEqualTo(REFUND_PATH);
        assertThat(stripeRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(stripeRequest.idempotencyKey()).isNull();
        assertThat(stripeRequest.form()).isEmpty();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "id", "payment_intent", "amount", "currency", "status" })
    void shouldReturnUnknownForIncompleteResponseWithoutCreatingAnotherRefund(String missingField) {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.remove(missingField);
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(refundResult.providerRefundId()).isNull();
        assertOnlyGetWasSent();
    }

    @ParameterizedTest
    @ValueSource(strings = { "created", "unsupported_status", "" })
    void shouldReturnUnknownForUnsupportedStatus(String providerStatus) {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.put("status", providerStatus);
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldReturnUnknownWhenReferencesDoNotMatch() {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.put("payment_intent", "pi_another_payment");
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldReturnUnknownWhenAmountDoesNotMatch() {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.put("amount", 24599);
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldReturnUnknownWhenCurrencyDoesNotMatch() {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.put("currency", "usd");
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldReturnUnknownWhenFailureHasNoReason() {
        var refundLookup = createRefundLookup();
        var providerResponse = refundPayload();
        providerResponse.put("status", "failed");
        providerResponse.remove("failure_reason");
        stripeStub.respondTo("GET", REFUND_PATH, 200, providerResponse.toString());

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldPreserveStripeApiFailureInsteadOfReturningFailedRefund() {
        var refundLookup = createRefundLookup();
        stripeStub.respondTo("GET", REFUND_PATH, 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Stripe temporarily unavailable.\"}}");

        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot reconcile Stripe refund.")
                .hasCauseInstanceOf(ApiException.class);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldPreserveNotFoundResponseAsProviderError() {
        var refundLookup = createRefundLookup();
        stripeStub.respondTo("GET", REFUND_PATH, 404,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"No such refund.\"}}");

        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(InvalidRequestException.class);
        assertOnlyGetWasSent();
    }

    @Test
    void shouldPreserveConnectionFailureInsteadOfReturningUnknownOrFailedRefund() {
        var refundLookup = createRefundLookup();
        stripeStub.disconnectOn("GET", REFUND_PATH);

        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasCauseInstanceOf(ApiConnectionException.class);
        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo(REFUND_PATH);
        });
    }

    private void assertOnlyGetWasSent() {
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo(REFUND_PATH);
        });
    }

    private RefundProviderLookup createRefundLookup() {
        return new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.MXN);
    }

    private ObjectNode refundPayload() {
        var providerResponse = objectMapper.createObjectNode();
        providerResponse.put("id", PROVIDER_REFUND_ID);
        providerResponse.put("object", "refund");
        providerResponse.put("payment_intent", PAYMENT_INTENT_ID);
        providerResponse.put("amount", 24600);
        providerResponse.put("currency", "mxn");
        providerResponse.put("status", "succeeded");
        providerResponse.put("failure_reason", "declined");
        return providerResponse;
    }
}
