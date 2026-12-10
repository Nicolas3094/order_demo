package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.orders.messages.orders_demo.app.StripeHttpStub;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.exception.AuthenticationException;
import com.stripe.exception.IdempotencyException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.param.RefundCreateParams;

@SpringJUnitConfig(StripeHttpTestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public class StripeRefundServiceIntegrationTest {

    @Autowired
    private StripeHttpStub stripeStub;
    @Autowired
    private StripeClient stripeClient;

    private StripeRefundService stripeRefundService;

    private static final String PAYMENT_INTENT_ID = "pi_1GszsK2eZvKYlo2CfhZyoZLp";
    private static final String REFUND_INTENT_ID = "re_1Nispe2eZvKYlo2Cd31jOCgZ";
    private static final String REFUNDS_PATH = "/v1/refunds";

    private UUID paymentRefundId;

    @BeforeEach
    void setUp() {
        paymentRefundId = UUID.randomUUID();
        stripeStub.reset();
        stripeStub.respondTo("POST", REFUNDS_PATH, 200,
                """
                        {
                          "id": "re_1Nispe2eZvKYlo2Cd31jOCgZ",
                          "object": "refund",
                          "amount": 1000,
                          "balance_transaction": "txn_1Nispe2eZvKYlo2CYezqFhEx",
                          "charge": "ch_1NirD82eZvKYlo2CIvbtLWuY",
                          "created": 1692942318,
                          "currency": "usd",
                          "destination_details": {
                            "card": {
                              "reference": "123456789012",
                              "reference_status": "available",
                              "reference_type": "acquirer_reference_number",
                              "type": "refund"
                            },
                            "type": "card"
                          },
                          "metadata": {},
                          "payment_intent": "pi_1GszsK2eZvKYlo2CfhZyoZLp",
                          "reason": null,
                          "receipt_number": null,
                          "source_transfer_reversal": null,
                          "status": "succeeded",
                          "transfer_reversal": null
                        }""");

        stripeRefundService = new StripeRefundService(stripeClient);
    }

    @Test
    void shouldCreateRefundWithAllValidEntries() throws Exception {
        var refundResponse = stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID);

        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(stripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString())
                .doesNotContainKeys("amount", "reason");
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertThat(refundResponse).isNotNull();
        assertThat(refundResponse.getId()).isEqualTo(REFUND_INTENT_ID);
        assertThat(refundResponse.getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundResponse.getAmount()).isEqualTo(1000L);
        assertThat(refundResponse.getCurrency()).isEqualTo("usd");
        assertThat(refundResponse.getStatus()).isEqualTo("succeeded");
    }

    @ParameterizedTest
    @EnumSource(RefundCreateParams.Reason.class)
    void shouldSendRefundReasonUsingStripeExpectedValue(RefundCreateParams.Reason refundReason) throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 200, refundResponseJson("succeeded", refundReason.getValue()));

        var refundResponse = stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, refundReason);

        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(stripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString())
                .containsEntry("reason", refundReason.getValue())
                .doesNotContainKey("amount");
        assertThat(refundResponse.getReason()).isEqualTo(refundReason.getValue());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "failed", "canceled", "requires_action" })
    void shouldReturnProviderRefundStatusWithoutAssumingSuccess(String refundStatus) throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 200, refundResponseJson(refundStatus, null));

        var refundResponse = stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID);

        assertThat(refundResponse.getId()).isEqualTo(REFUND_INTENT_ID);
        assertThat(refundResponse.getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundResponse.getAmount()).isEqualTo(1000L);
        assertThat(refundResponse.getCurrency()).isEqualTo("usd");
        assertThat(refundResponse.getStatus()).isEqualTo(refundStatus);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReuseSameProviderKeyAndParametersWhenRefundRequestIsRetried() throws Exception {
        var refundReason = RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER;

        stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, refundReason);
        stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, refundReason);

        var firstStripeRequest = stripeStub.awaitRequest();
        var repeatedStripeRequest = stripeStub.awaitRequest();
        assertThat(firstStripeRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(firstStripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("reason", "requested_by_customer")
                .doesNotContainKey("amount");
        assertThat(repeatedStripeRequest).isEqualTo(firstStripeRequest);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateStripeRejectionWithCodeAndParameterWithoutRetrying() throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 400, """
                {"error":{"type":"invalid_request_error","message":"Payment has already been refunded.",
                 "code":"charge_already_refunded","param":"payment_intent"}}
                """);

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
                .isInstanceOfSatisfying(InvalidRequestException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(400);
                    assertThat(stripeFailure.getCode()).isEqualTo("charge_already_refunded");
                    assertThat(stripeFailure.getParam()).isEqualTo("payment_intent");
                    assertThat(stripeFailure.getMessage()).contains("Payment has already been refunded.");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateAuthenticationFailureWithoutRetrying() throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 401, """
                {"error":{"type":"invalid_request_error","message":"Invalid API Key provided."}}
                """);

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
                .isInstanceOfSatisfying(AuthenticationException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(401);
                    assertThat(stripeFailure.getMessage()).contains("Invalid API Key provided.");
                });

        assertThat(stripeStub.awaitRequest().path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateProviderApiFailureWithoutReturningRefundOrRetrying() throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 500, """
                {"error":{"type":"api_error","message":"Stripe refund service unavailable."}}
                """);

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
                .isInstanceOfSatisfying(ApiException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(500);
                    assertThat(stripeFailure.getMessage()).contains("Stripe refund service unavailable.");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateIdempotencyConflictWithoutReturningRefund() throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 400, """
                {"error":{"type":"idempotency_error","message":"Key was already used with different parameters."}}
                """);

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
                .isInstanceOfSatisfying(IdempotencyException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(400);
                    assertThat(stripeFailure.getMessage()).contains("different parameters");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateConnectionFailureWhileKeepingRefundRequestIdentity() {
        stripeStub.disconnectOn("POST", REFUNDS_PATH);

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
                .isInstanceOf(ApiConnectionException.class);

        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("POST");
            assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH);
            assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + paymentRefundId);
            assertThat(stripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("metadata[paymentRefundId]", paymentRefundId.toString())
                    .doesNotContainKeys("amount", "reason");
        });
    }

    @Test
    void shouldRetrieveKnownRefundDirectlyByProviderRefundId() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH + "/" + REFUND_INTENT_ID, 200,
                lookupRefundJson(REFUND_INTENT_ID, PAYMENT_INTENT_ID,
                        Map.of("paymentRefundId", paymentRefundId.toString())));

        var retrievedRefund = stripeRefundService.retrieveStripeRefund(REFUND_INTENT_ID);

        assertThat(retrievedRefund).isPresent();
        assertThat(retrievedRefund.orElseThrow().getId()).isEqualTo(REFUND_INTENT_ID);
        assertThat(retrievedRefund.orElseThrow().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("GET");
        assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH + "/" + REFUND_INTENT_ID);
        assertThat(stripeRequest.queryParameters()).isEmpty();
        assertThat(stripeRequest.idempotencyKey()).isNull();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateMissingRefundInsteadOfReturningAnEmptySuccessfulLookup() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH + "/re_missing", 404, """
                {"error":{"type":"invalid_request_error","code":"resource_missing",
                 "param":"id","message":"No such refund."}}
                """);

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefund("re_missing"))
                .isInstanceOf(InvalidRequestException.class);

        assertThat(stripeStub.awaitRequest().path()).isEqualTo(REFUNDS_PATH + "/re_missing");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateApiFailureWhenRetrievingKnownRefund() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH + "/" + REFUND_INTENT_ID, 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"Lookup unavailable.\"}}");

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefund(REFUND_INTENT_ID))
                .isInstanceOf(ApiException.class);

        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateConnectionFailureWhenRetrievingKnownRefund() {
        stripeStub.disconnectOn("GET", REFUNDS_PATH + "/" + REFUND_INTENT_ID);

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefund(REFUND_INTENT_ID))
                .isInstanceOf(ApiConnectionException.class);

        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("GET");
            assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH + "/" + REFUND_INTENT_ID);
        });
    }

    @Test
    void shouldFindMatchingMetadataAndFilterStripeListByPaymentIntent() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH, 200, refundPage(false,
                lookupRefundJson(REFUND_INTENT_ID, PAYMENT_INTENT_ID,
                        Map.of("paymentRefundId", paymentRefundId.toString()))));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isPresent();
        assertThat(retrievedRefund.orElseThrow().getId()).isEqualTo(REFUND_INTENT_ID);
        assertThat(retrievedRefund.orElseThrow().getMetadata())
                .containsEntry("paymentRefundId", paymentRefundId.toString());
        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("GET");
        assertThat(stripeRequest.queryParameters()).containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("limit", "100");
        assertThat(stripeRequest.idempotencyKey()).isNull();
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldSkipUnrelatedMetadataBeforeReturningMatchingRefund() throws Exception {
        String missingMetadataRefund = lookupRefundJson("re_no_metadata", PAYMENT_INTENT_ID, null);
        String missingKeyRefund = lookupRefundJson("re_wrong_key", PAYMENT_INTENT_ID,
                Map.of("anotherKey", paymentRefundId.toString()));
        String differentValueRefund = lookupRefundJson("re_wrong_value", PAYMENT_INTENT_ID,
                Map.of("paymentRefundId", UUID.randomUUID().toString()));
        String matchingRefund = lookupRefundJson(REFUND_INTENT_ID, PAYMENT_INTENT_ID,
                Map.of("paymentRefundId", paymentRefundId.toString()));
        stripeStub.respondTo("GET", REFUNDS_PATH, 200,
                refundPage(false, missingMetadataRefund, missingKeyRefund, differentValueRefund, matchingRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isPresent();
        assertThat(retrievedRefund.orElseThrow().getId()).isEqualTo(REFUND_INTENT_ID);
        assertThat(stripeStub.receivedRequests()).hasSize(1);
    }

    @Test
    void shouldReturnEmptyWhenStripeListHasNoRefunds() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH, 200, refundPage(false));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isEmpty();
        assertThat(stripeStub.receivedRequests()).singleElement().satisfies(stripeRequest ->
                assertThat(stripeRequest.method()).isEqualTo("GET"));
    }

    @Test
    void shouldContinueToNextPageUsingCursorAndKeepingPaymentIntentFilter() throws Exception {
        String firstPageLastRefundId = "re_first_page_last";
        respondToFirstRefundPage(firstPageLastRefundId);
        stripeStub.respondTo("GET", REFUNDS_PATH,
                Map.of("payment_intent", PAYMENT_INTENT_ID, "limit", "100", "starting_after", firstPageLastRefundId),
                200, refundPage(false, lookupRefundJson(REFUND_INTENT_ID, PAYMENT_INTENT_ID,
                        Map.of("paymentRefundId", paymentRefundId.toString()))));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isPresent();
        assertThat(retrievedRefund.orElseThrow().getId()).isEqualTo(REFUND_INTENT_ID);
        var firstStripeRequest = stripeStub.awaitRequest();
        var secondStripeRequest = stripeStub.awaitRequest();
        assertThat(firstStripeRequest.queryParameters()).doesNotContainKey("starting_after");
        assertThat(secondStripeRequest.queryParameters()).containsEntry("starting_after", firstPageLastRefundId)
                .containsEntry("payment_intent", PAYMENT_INTENT_ID)
                .containsEntry("limit", "100");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReturnEmptyOnlyAfterEveryPageHasBeenChecked() throws Exception {
        String firstPageLastRefundId = "re_first_page_last";
        respondToFirstRefundPage(firstPageLastRefundId);
        stripeStub.respondTo("GET", REFUNDS_PATH,
                Map.of("payment_intent", PAYMENT_INTENT_ID, "limit", "100", "starting_after", firstPageLastRefundId),
                200, refundPage(false, lookupRefundJson("re_second_page", PAYMENT_INTENT_ID,
                        Map.of("paymentRefundId", UUID.randomUUID().toString()))));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isEmpty();
        assertThat(stripeStub.receivedRequests()).hasSize(2)
                .allSatisfy(stripeRequest -> assertThat(stripeRequest.method()).isEqualTo("GET"));
    }

    @Test
    void shouldStopPagingAsSoonAsMatchingRefundIsFound() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH, 200, refundPage(true,
                lookupRefundJson(REFUND_INTENT_ID, PAYMENT_INTENT_ID,
                        Map.of("paymentRefundId", paymentRefundId.toString()))));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isPresent();
        assertThat(stripeStub.receivedRequests()).hasSize(1);
    }

    @Test
    void shouldPropagateFirstPageFailureInsteadOfReportingRefundNotFound() throws Exception {
        stripeStub.respondTo("GET", REFUNDS_PATH, 500,
                "{\"error\":{\"type\":\"api_error\",\"message\":\"List unavailable.\"}}");

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString()))
                .isInstanceOf(ApiException.class);

        assertThat(stripeStub.awaitRequest().method()).isEqualTo("GET");
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateNextPageFailureInsteadOfReportingRefundNotFound() throws Exception {
        String firstPageLastRefundId = "re_first_page_last";
        respondToFirstRefundPage(firstPageLastRefundId);
        stripeStub.respondTo("GET", REFUNDS_PATH,
                Map.of("payment_intent", PAYMENT_INTENT_ID, "limit", "100", "starting_after", firstPageLastRefundId),
                500, "{\"error\":{\"type\":\"api_error\",\"message\":\"Next page unavailable.\"}}");

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString()))
                .isInstanceOf(RuntimeException.class)
                .hasCauseInstanceOf(ApiException.class);

        assertThat(stripeStub.receivedRequests()).hasSize(2);
    }

    private void respondToFirstRefundPage(String lastRefundId) {
        stripeStub.respondTo("GET", REFUNDS_PATH,
                Map.of("payment_intent", PAYMENT_INTENT_ID, "limit", "100"), 200,
                refundPage(true, lookupRefundJson(lastRefundId, PAYMENT_INTENT_ID,
                        Map.of("paymentRefundId", UUID.randomUUID().toString()))));
    }

    private String lookupRefundJson(String providerRefundId, String paymentIntentId, Map<String, String> metadata) {
        var objectMapper = new ObjectMapper();
        var refundObject = objectMapper.createObjectNode();
        refundObject.put("id", providerRefundId);
        refundObject.put("object", "refund");
        refundObject.put("payment_intent", paymentIntentId);
        refundObject.put("amount", 1000);
        refundObject.put("currency", "usd");
        refundObject.put("status", "pending");
        refundObject.set("metadata", objectMapper.valueToTree(metadata));
        return refundObject.toString();
    }

    private String refundPage(boolean hasMore, String... refundObjects) {
        return """
                {"object":"list","data":[%s],"has_more":%s,"url":"/v1/refunds"}
                """.formatted(String.join(",", refundObjects), hasMore);
    }

    private String refundResponseJson(String refundStatus, String refundReason) {
        String reasonJson = refundReason == null ? "null" : "\"" + refundReason + "\"";
        return """
                {
                    "id":"%s",
                    "object":"refund",
                    "amount":1000,
                    "currency":"usd",
                    "payment_intent":"%s",
                    "status":"%s",
                    "reason":%s
                }
                """.formatted(REFUND_INTENT_ID, PAYMENT_INTENT_ID, refundStatus, reasonJson);
    }
}
