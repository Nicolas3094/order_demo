package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    private static final String PAYMENT_INTENT = "pi_1GszsK2eZvKYlo2CfhZyoZLp";
    private static final String REFUND_ID = "re_1Nispe2eZvKYlo2Cd31jOCgZ";
    private static final String IDEMPOTENCY_KEY = "local-refund-001";
    private static final String REFUNDS_PATH = "/v1/refunds";

    @BeforeEach
    void setUp() {
        stripeStub.reset();
        stripeStub.respondTo("POST",
                "/v1/refunds",
                200,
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
        var refundResponse = stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY);

        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeRequest.authorization()).isEqualTo("Bearer sk_test_local_http_stub");
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
        assertThat(stripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT)
                .doesNotContainKeys("amount", "reason");
        assertThat(stripeStub.receivedRequests()).isEmpty();
        assertThat(refundResponse).isNotNull();
        assertThat(refundResponse.getId()).isEqualTo("re_1Nispe2eZvKYlo2Cd31jOCgZ");
        assertThat(refundResponse.getPaymentIntent()).isEqualTo(PAYMENT_INTENT);
        assertThat(refundResponse.getAmount()).isEqualTo(1000L);
        assertThat(refundResponse.getCurrency()).isEqualTo("usd");
        assertThat(refundResponse.getStatus()).isEqualTo("succeeded");
    }

    @ParameterizedTest
    @EnumSource(RefundCreateParams.Reason.class)
    void shouldSendRefundReasonUsingStripeExpectedValue(RefundCreateParams.Reason refundReason) throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 200, refundResponseJson("succeeded", refundReason.getValue()));

        var refundResponse = stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY, refundReason);

        var stripeRequest = stripeStub.awaitRequest();
        assertThat(stripeRequest.method()).isEqualTo("POST");
        assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
        assertThat(stripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT)
                .containsEntry("reason", refundReason.getValue())
                .doesNotContainKey("amount");
        assertThat(refundResponse.getReason()).isEqualTo(refundReason.getValue());
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "failed", "canceled", "requires_action" })
    void shouldReturnProviderRefundStatusWithoutAssumingSuccess(String refundStatus) throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 200, refundResponseJson(refundStatus, null));

        var refundResponse = stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY);

        assertThat(refundResponse.getId()).isEqualTo(REFUND_ID);
        assertThat(refundResponse.getPaymentIntent()).isEqualTo(PAYMENT_INTENT);
        assertThat(refundResponse.getAmount()).isEqualTo(1000L);
        assertThat(refundResponse.getCurrency()).isEqualTo("usd");
        assertThat(refundResponse.getStatus()).isEqualTo(refundStatus);
        assertThat(stripeStub.awaitRequest().path()).isEqualTo(REFUNDS_PATH);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldReuseSameProviderKeyAndParametersWhenRefundRequestIsRetried() throws Exception {
        var refundReason = RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER;

        stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY, refundReason);
        stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY, refundReason);

        var firstStripeRequest = stripeStub.awaitRequest();
        var repeatedStripeRequest = stripeStub.awaitRequest();
        assertThat(firstStripeRequest.idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
        assertThat(firstStripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT)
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

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY))
                .isInstanceOfSatisfying(InvalidRequestException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(400);
                    assertThat(stripeFailure.getCode()).isEqualTo("charge_already_refunded");
                    assertThat(stripeFailure.getParam()).isEqualTo("payment_intent");
                    assertThat(stripeFailure.getMessage()).contains("Payment has already been refunded.");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateAuthenticationFailureWithoutRetrying() throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 401, """
                {"error":{"type":"invalid_request_error","message":"Invalid API Key provided."}}
                """);

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY))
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

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY))
                .isInstanceOfSatisfying(ApiException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(500);
                    assertThat(stripeFailure.getMessage()).contains("Stripe refund service unavailable.");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateIdempotencyConflictWithoutReturningRefund() throws Exception {
        stripeStub.respondTo("POST", REFUNDS_PATH, 400, """
                {"error":{"type":"idempotency_error","message":"Key was already used with different parameters."}}
                """);

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY))
                .isInstanceOfSatisfying(IdempotencyException.class, stripeFailure -> {
                    assertThat(stripeFailure.getStatusCode()).isEqualTo(400);
                    assertThat(stripeFailure.getMessage()).contains("different parameters");
                });

        assertThat(stripeStub.awaitRequest().idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
        assertThat(stripeStub.receivedRequests()).isEmpty();
    }

    @Test
    void shouldPropagateConnectionFailureWhileKeepingRefundRequestIdentity() {
        stripeStub.disconnectOn("POST", REFUNDS_PATH);

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT, IDEMPOTENCY_KEY))
                .isInstanceOf(ApiConnectionException.class);

        assertThat(stripeStub.receivedRequests()).isNotEmpty().allSatisfy(stripeRequest -> {
            assertThat(stripeRequest.method()).isEqualTo("POST");
            assertThat(stripeRequest.path()).isEqualTo(REFUNDS_PATH);
            assertThat(stripeRequest.idempotencyKey()).isEqualTo("refund:" + IDEMPOTENCY_KEY);
            assertThat(stripeRequest.form()).containsEntry("payment_intent", PAYMENT_INTENT)
                    .doesNotContainKeys("amount", "reason");
        });
    }

    private String refundResponseJson(String refundStatus, String refundReason) {
        String reasonJson = refundReason == null ? "null" : "\"" + refundReason + "\"";
        return """
                {"id":"%s","object":"refund","amount":1000,"currency":"usd",
                 "payment_intent":"%s","status":"%s","reason":%s}
                """.formatted(REFUND_ID, PAYMENT_INTENT, refundStatus, reasonJson);
    }
}
