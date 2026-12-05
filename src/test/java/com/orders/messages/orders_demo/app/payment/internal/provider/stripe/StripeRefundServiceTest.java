package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.ApiException;
import com.stripe.model.Refund;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import com.stripe.service.RefundService;
import com.stripe.service.V1Services;

@ExtendWith(MockitoExtension.class)
class StripeRefundServiceTest {
    private static final String PAYMENT_INTENT_ID = "pi_test_refund";
    private static final String REFUND_IDEMPOTENCY_KEY = "local-refund-001";

    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private RefundService refundService;

    @Captor
    ArgumentCaptor<RefundCreateParams> refundParamsCaptor;
    @Captor
    ArgumentCaptor<RequestOptions> requestOptionsCaptor;

    private StripeRefundService stripeRefundService;

    @BeforeEach
    void setUp() {
        stripeRefundService = new StripeRefundService(stripeClient);
    }

    @ParameterizedTest
    @EnumSource(RefundCreateParams.Reason.class)
    void createRefund_WhenReasonIsProvided_ShouldRequestFullRefundWithReasonAndStableKey(
            RefundCreateParams.Reason reason) throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        var refundResponse = stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY, reason);

        verify(refundService).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getValue().getReason()).isEqualTo(reason);
        assertThat(refundParamsCaptor.getValue().getAmount()).isNull();
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey()).isEqualTo("refund:" + REFUND_IDEMPOTENCY_KEY);
        assertThat(refundResponse).isSameAs(expectedRefund);
        assertThat(refundResponse.getStatus()).isEqualTo("pending");
    }

    @Test
    void createRefund_WhenReasonIsNull_ShouldRequestFullRefundWithoutReason() throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        var refundResponse = stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY, null);

        verify(refundService).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getValue().getReason()).isNull();
        assertThat(refundParamsCaptor.getValue().getAmount()).isNull();
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey()).isEqualTo("refund:" + REFUND_IDEMPOTENCY_KEY);
        assertThat(refundResponse).isSameAs(expectedRefund);
    }

    @Test
    void createRefund_WhenReasonIsOmitted_ShouldRequestFullRefundWithoutReason() throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        var refundResponse = stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY);

        verify(refundService).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getValue().getReason()).isNull();
        assertThat(refundParamsCaptor.getValue().getAmount()).isNull();
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey()).isEqualTo("refund:" + REFUND_IDEMPOTENCY_KEY);
        assertThat(refundResponse).isSameAs(expectedRefund);
    }

    @Test
    void createRefund_WhenSameOperationIsRetried_ShouldSendSameProviderKeyAndParameters() throws Exception {
        var expectedRefund = createPendingRefund();
        var refundReason = RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER;
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY, refundReason);
        stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY, refundReason);

        verify(refundService, times(2)).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getAllValues()).extracting(RefundCreateParams::getPaymentIntent)
                .containsExactly(PAYMENT_INTENT_ID, PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getAllValues()).extracting(RefundCreateParams::getReason)
                .containsExactly(refundReason, refundReason);
        assertThat(refundParamsCaptor.getAllValues()).extracting(RefundCreateParams::getAmount)
                .containsOnlyNulls();
        assertThat(requestOptionsCaptor.getAllValues()).extracting(RequestOptions::getIdempotencyKey)
                .containsExactly("refund:" + REFUND_IDEMPOTENCY_KEY, "refund:" + REFUND_IDEMPOTENCY_KEY);
    }

    @Test
    void createRefund_WhenOperationsHaveDifferentKeys_ShouldSendDifferentProviderKeys() throws Exception {
        String anotherRefundKey = "local-refund-002";
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY);
        stripeRefundService.createRefund(PAYMENT_INTENT_ID, anotherRefundKey);

        verify(refundService, times(2)).create(any(RefundCreateParams.class), requestOptionsCaptor.capture());
        assertThat(requestOptionsCaptor.getAllValues()).extracting(RequestOptions::getIdempotencyKey)
                .containsExactly("refund:" + REFUND_IDEMPOTENCY_KEY, "refund:" + anotherRefundKey);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void createRefund_WhenPaymentIntentIdIsMissing_ShouldRejectWithoutCallingStripe(String paymentIntentId) {
        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentIntentId, REFUND_IDEMPOTENCY_KEY))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Payment intent ID is required.");

        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void createRefund_WhenIdempotencyKeyIsMissing_ShouldRejectWithoutCallingStripe(String idempotencyKey) {
        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT_ID, idempotencyKey))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Idempotency key is required.");

        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void createRefund_WhenStripeConnectionFails_ShouldPropagateOriginalException() throws Exception {
        var stripeConnectionFailure = new ApiConnectionException("Stripe refund request timed out.");
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenThrow(stripeConnectionFailure);

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY))
                .isSameAs(stripeConnectionFailure);

        verify(refundService).create(any(RefundCreateParams.class), any(RequestOptions.class));
    }

    @Test
    void createRefund_WhenStripeReturnsAnApiError_ShouldPropagateOriginalException() throws Exception {
        var stripeApiFailure = new ApiException("Stripe refund unavailable.", "req_refund_error", "api_error", 500,
                null);
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenThrow(stripeApiFailure);

        assertThatThrownBy(() -> stripeRefundService.createRefund(PAYMENT_INTENT_ID, REFUND_IDEMPOTENCY_KEY))
                .isSameAs(stripeApiFailure);

        verify(refundService).create(any(RefundCreateParams.class), any(RequestOptions.class));
    }

    private void mockRefundService() {
        when(stripeClient.v1()).thenReturn(stripeV1Services);
        when(stripeV1Services.refunds()).thenReturn(refundService);
    }

    private Refund createPendingRefund() {
        var refund = new Refund();
        refund.setId("re_test_refund");
        refund.setPaymentIntent(PAYMENT_INTENT_ID);
        refund.setAmount(24600L);
        refund.setCurrency("mxn");
        refund.setStatus("pending");
        return refund;
    }
}
