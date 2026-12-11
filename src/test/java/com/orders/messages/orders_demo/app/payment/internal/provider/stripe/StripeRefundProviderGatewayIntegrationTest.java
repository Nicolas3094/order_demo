package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.CsvSource;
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
import com.orders.messages.orders_demo.app.payment.internal.refund.RefundRecoveryRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;
import com.orders.messages.orders_demo.app.payment.api.RefundReason;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderRequest;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.InvalidRequestException;

@SpringJUnitConfig(classes = {
        StripeHttpTestConfiguration.class,
        StripeAmountConverter.class,
        StripeRefundService.class,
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

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void shouldRecoverExistingRefundByMetadataRegardlessOfCreationPermission(boolean canRetryCreation) {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, canRetryCreation);
        var existingRefundPayload = refundPayload();
        existingRefundPayload.putObject("metadata").put("paymentRefundId", paymentRefundId.toString());
        stripeStub.respondTo("GET", "/v1/refunds", 200, refundListPayload(existingRefundPayload, false));

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertRecoveredRefund(refundProviderResult, RefundStatus.SUCCEEDED);
        assertMetadataLookupOnly();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void shouldCreateRefundAfterEmptyLookupWhenCreationIsAllowed(RefundStatus refundStatus) throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        var createdRefundPayload = refundPayload();
        createdRefundPayload.put("status", refundStatus.getName());
        stripeStub.respondTo("GET", "/v1/refunds", 200, emptyRefundListPayload());
        stripeStub.respondTo("POST", "/v1/refunds", 200, createdRefundPayload.toString());

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertRecoveredRefund(refundProviderResult, refundStatus);
        var lookupRequest = stripeStub.awaitRequest();
        assertThat(lookupRequest.method()).isEqualTo("GET");
        assertThat(lookupRequest.queryParameters()).containsEntry("payment_intent", PAYMENT_INTENT_ID);
        var creationRequest = stripeStub.awaitRequest();
        assertThat(creationRequest.method()).isEqualTo("POST");
        assertThat(creationRequest.path()).isEqualTo("/v1/refunds");
        assertThat(creationRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(creationRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(creationRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString())
                .doesNotContainKeys("amount", "reason");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReturnUnknownWithoutCreatingRefundWhenCreationIsNotAllowedAndNoMetadataMatches() {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, false);
        stripeStub.respondTo("GET", "/v1/refunds", 200, emptyRefundListPayload());

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertThat(refundProviderResult).isEqualTo(
                new RefundProviderResult(RefundStatus.UNKNOWN, null, null, null, null, null));
        assertMetadataLookupOnly();
    }

    @Test
    void shouldFollowMetadataPaginationAndRecoverRefundWithoutCreatingAnother() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, false);
        var unrelatedRefundPayload = refundPayload();
        unrelatedRefundPayload.put("id", "re_unrelated");
        unrelatedRefundPayload.putObject("metadata").put("paymentRefundId", UUID.randomUUID().toString());
        var matchingRefundPayload = refundPayload();
        matchingRefundPayload.putObject("metadata").put("paymentRefundId", paymentRefundId.toString());
        stripeStub.respondTo("GET", "/v1/refunds",
                Map.of("payment_intent", PAYMENT_INTENT_ID, "limit", "100"),
                200, refundListPayload(unrelatedRefundPayload, true));
        stripeStub.respondTo("GET", "/v1/refunds",
                Map.of("payment_intent", PAYMENT_INTENT_ID, "limit", "100", "starting_after", "re_unrelated"),
                200, refundListPayload(matchingRefundPayload, false));

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertRecoveredRefund(refundProviderResult, RefundStatus.SUCCEEDED);
        assertThat(stripeStub.receivedRequests()).hasSize(2).allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo("/v1/refunds");
        });
        stripeStub.awaitRequest();
        assertThat(stripeStub.awaitRequest().queryParameters()).containsEntry("starting_after", "re_unrelated");
    }

    @Test
    void shouldNotCreateRefundWhenMetadataLookupFails() {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        stripeStub.respondTo("GET", "/v1/refunds", 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Unavailable\"}}");

        Throwable recoveryFailure = catchThrowable(() -> stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe refund.").hasCauseInstanceOf(ApiException.class);
        assertMetadataLookupOnly();
    }

    @Test
    void shouldPreserveProviderFailureWhenRefundCreationFails() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        stripeStub.respondTo("GET", "/v1/refunds", 200, emptyRefundListPayload());
        stripeStub.respondTo("POST", "/v1/refunds", 400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Cannot refund\"}}");

        Throwable recoveryFailure = catchThrowable(() -> stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe refund.").hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        var creationRequest = stripeStub.awaitRequest();
        assertThat(creationRequest.method()).isEqualTo("POST");
        assertThat(creationRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
            "DUPLICATE,duplicate",
            "FRAUDULENT,fraudulent",
            "REQUESTED_BY_CUSTOMER,requested_by_customer"
    })
    void shouldSendBusinessReasonAsStripeReasonWhenCreatingRefund(RefundReason refundReason, String stripeReason)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, refundReason);
        stripeStub.respondTo("POST", "/v1/refunds", 200, refundPayload().toString());

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertRecoveredRefund(refundProviderResult, RefundStatus.SUCCEEDED);
        var creationRequest = stripeStub.awaitRequest();
        assertThat(creationRequest.method()).isEqualTo("POST");
        assertThat(creationRequest.path()).isEqualTo("/v1/refunds");
        assertThat(creationRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(creationRequest.form()).containsEntry("reason", stripeReason)
                .containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldOmitReasonFromStripeRequestWhenBusinessReasonIsAbsent() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        stripeStub.respondTo("POST", "/v1/refunds", 200, refundPayload().toString());

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertRecoveredRefund(refundProviderResult, RefundStatus.SUCCEEDED);
        var creationRequest = stripeStub.awaitRequest();
        assertThat(creationRequest.method()).isEqualTo("POST");
        assertThat(creationRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(creationRequest.form()).doesNotContainKey("reason")
                .containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void shouldReturnProviderOutcomeWhenCreatingRefundDirectly(RefundStatus refundStatus) throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        var providerResponse = refundPayload();
        providerResponse.put("status", refundStatus.getName());
        stripeStub.respondTo("POST", "/v1/refunds", 200, providerResponse.toString());

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertRecoveredRefund(refundProviderResult, refundStatus);
        var creationRequest = stripeStub.awaitRequest();
        assertThat(creationRequest.method()).isEqualTo("POST");
        assertThat(creationRequest.path()).isEqualTo("/v1/refunds");
        assertThat(creationRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(creationRequest.form()).doesNotContainKey("amount");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReuseSameIdempotencyKeyAndMetadataWhenCreationIsRepeated() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, RefundReason.DUPLICATE);
        stripeStub.respondTo("POST", "/v1/refunds", 200, refundPayload().toString());

        var firstRefundResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);
        var repeatedRefundResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertThat(repeatedRefundResult).isEqualTo(firstRefundResult);
        var firstCreationRequest = stripeStub.awaitRequest();
        var repeatedCreationRequest = stripeStub.awaitRequest();
        assertThat(firstCreationRequest.method()).isEqualTo("POST");
        assertThat(firstCreationRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(repeatedCreationRequest.idempotencyKey()).isEqualTo(firstCreationRequest.idempotencyKey());
        assertThat(repeatedCreationRequest.form()).isEqualTo(firstCreationRequest.form())
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString())
                .containsEntry("reason", "duplicate");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPreserveApiFailureWhenDirectCreationFailsWithoutReturningFailedRefund() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        stripeStub.respondTo("POST", "/v1/refunds", 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Unavailable\"}}");

        Throwable creationFailure = catchThrowable(() -> stripeRefundProviderGateway.createRefund(refundProviderRequest));

        assertThat(creationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Refunding error with Stripe.").hasCauseInstanceOf(ApiException.class);
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("POST");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPreserveInvalidRequestFailureFromDirectCreation() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        stripeStub.respondTo("POST", "/v1/refunds", 400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"Already refunded\"}}");

        Throwable creationFailure = catchThrowable(() -> stripeRefundProviderGateway.createRefund(refundProviderRequest));

        assertThat(creationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Refunding error with Stripe.").hasCauseInstanceOf(InvalidRequestException.class);
        assertThat(stripeStub.awaitRequest().method()).isEqualTo("POST");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPreserveConnectionFailureFromDirectCreationWithoutAnotherOperation() {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        stripeStub.disconnectOn("POST", "/v1/refunds");

        Throwable creationFailure = catchThrowable(() -> stripeRefundProviderGateway.createRefund(refundProviderRequest));

        assertThat(creationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Refunding error with Stripe.").hasCauseInstanceOf(ApiConnectionException.class);
        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("POST");
            assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        });
    }

    @Test
    void shouldReturnUnknownForUnsupportedDirectCreationStatusWithoutAnotherRequest() {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        var providerResponse = refundPayload();
        providerResponse.put("status", "new_provider_status");
        stripeStub.respondTo("POST", "/v1/refunds", 200, providerResponse.toString());

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertThat(refundProviderResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(refundProviderResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(stripeStub.receivedRequests()).singleElement()
                .satisfies(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("POST"));
    }

    @Test
    void shouldIgnoreAnotherRefundMetadataWithoutCreatingOutsideRecoveryWindow() {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, false);
        var unrelatedRefundPayload = refundPayload();
        unrelatedRefundPayload.putObject("metadata").put("paymentRefundId", UUID.randomUUID().toString());
        stripeStub.respondTo("GET", "/v1/refunds", 200, refundListPayload(unrelatedRefundPayload, false));

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertThat(refundProviderResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertMetadataLookupOnly();
    }

    @Test
    void shouldNotRetryCreationWhenConnectionIsLostDuringMetadataLookup() {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        stripeStub.disconnectOn("GET", "/v1/refunds");

        Throwable recoveryFailure = catchThrowable(() -> stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe refund.").hasCauseInstanceOf(ApiConnectionException.class);
        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo("/v1/refunds");
        });
    }

    private void assertRecoveredRefund(RefundProviderResult refundProviderResult, RefundStatus refundStatus) {
        assertThat(refundProviderResult.status()).isEqualTo(refundStatus);
        assertThat(refundProviderResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(refundProviderResult.providerPaymentRef()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundProviderResult.amount()).isEqualByComparingTo("246.00");
        assertThat(refundProviderResult.currency()).isEqualTo(Currency.MXN);
        assertThat(refundProviderResult.failureReason()).isEqualTo("declined");
    }

    private void assertMetadataLookupOnly() {
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo("/v1/refunds");
            assertThat(stripeRequest.queryParameters()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                    .containsEntry("limit", "100");
            assertThat(stripeRequest.idempotencyKey()).isNull();
        });
    }

    private String refundListPayload(ObjectNode refundPayload, boolean hasMore) {
        var refundListPayload = objectMapper.createObjectNode();
        refundListPayload.put("object", "list");
        refundListPayload.put("url", "/v1/refunds");
        refundListPayload.put("has_more", hasMore);
        refundListPayload.putArray("data").add(refundPayload);
        return refundListPayload.toString();
    }

    private String emptyRefundListPayload() {
        var refundListPayload = objectMapper.createObjectNode();
        refundListPayload.put("object", "list");
        refundListPayload.put("url", "/v1/refunds");
        refundListPayload.put("has_more", false);
        refundListPayload.putArray("data");
        return refundListPayload.toString();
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
