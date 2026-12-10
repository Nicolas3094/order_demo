package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

import java.util.UUID;
import java.util.List;
import java.util.Map;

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
import com.stripe.model.StripeCollection;
import com.stripe.param.RefundListParams;
import com.stripe.exception.InvalidRequestException;
import com.stripe.net.RequestOptions;
import com.stripe.param.RefundCreateParams;
import com.stripe.service.RefundService;
import com.stripe.service.V1Services;

@ExtendWith(MockitoExtension.class)
class StripeRefundServiceTest {

    private static final String PAYMENT_INTENT_ID = "pi_test_refund";

    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private RefundService refundService;

    @Mock
    private StripeCollection<Refund> stripeRefundCollection;

    @Captor
    ArgumentCaptor<RefundListParams> refundListParamsCaptor;
    @Captor
    ArgumentCaptor<RefundCreateParams> refundParamsCaptor;
    @Captor
    ArgumentCaptor<RequestOptions> requestOptionsCaptor;

    private StripeRefundService stripeRefundService;

    private UUID paymentRefundId;

    @BeforeEach
    void setUp() {
        stripeRefundService = new StripeRefundService(stripeClient);
        paymentRefundId = UUID.randomUUID();
    }

    @ParameterizedTest
    @EnumSource(RefundCreateParams.Reason.class)
    void createRefund_WhenReasonIsProvided_ShouldRequestFullRefundWithReasonAndStableKey(
            RefundCreateParams.Reason reason) throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        var refundResponse = stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, reason);

        verify(refundService).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getValue().getMetadata())
                .asInstanceOf(MAP)
                .containsEntry("paymentRefundId", paymentRefundId.toString());
        assertThat(refundParamsCaptor.getValue().getReason()).isEqualTo(reason);
        assertThat(refundParamsCaptor.getValue().getAmount()).isNull();
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(refundResponse).isSameAs(expectedRefund);
        assertThat(refundResponse.getStatus()).isEqualTo("pending");
    }

    @Test
    void createRefund_WhenReasonIsNull_ShouldRequestFullRefundWithoutReason() throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        var refundResponse = stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, null);

        verify(refundService).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getValue().getMetadata())
                .asInstanceOf(MAP)
                .containsEntry("paymentRefundId", paymentRefundId.toString());
        assertThat(refundParamsCaptor.getValue().getReason()).isNull();
        assertThat(refundParamsCaptor.getValue().getAmount()).isNull();
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(refundResponse).isSameAs(expectedRefund);
    }

    @Test
    void createRefund_WhenReasonIsOmitted_ShouldRequestFullRefundWithoutReason() throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        var refundResponse = stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID);

        verify(refundService).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getValue().getMetadata())
                .asInstanceOf(MAP)
                .containsEntry("paymentRefundId", paymentRefundId.toString());
        assertThat(refundParamsCaptor.getValue().getReason()).isNull();
        assertThat(refundParamsCaptor.getValue().getAmount()).isNull();
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey()).isEqualTo("refund:" + paymentRefundId);
        assertThat(refundResponse).isSameAs(expectedRefund);
    }

    @Test
    void createRefund_WhenSameOperationIsRetried_ShouldSendSameProviderKeyAndParameters() throws Exception {
        var expectedRefund = createPendingRefund();
        var refundReason = RefundCreateParams.Reason.REQUESTED_BY_CUSTOMER;
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, refundReason);
        stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, refundReason);

        verify(refundService, times(2)).create(refundParamsCaptor.capture(), requestOptionsCaptor.capture());
        assertThat(refundParamsCaptor.getAllValues()).extracting(RefundCreateParams::getPaymentIntent)
                .containsExactly(PAYMENT_INTENT_ID, PAYMENT_INTENT_ID);
        assertThat(refundParamsCaptor.getAllValues()).extracting(RefundCreateParams::getReason)
                .containsExactly(refundReason, refundReason);
        assertThat(refundParamsCaptor.getAllValues()).extracting(RefundCreateParams::getAmount)
                .containsOnlyNulls();
        assertThat(requestOptionsCaptor.getAllValues()).extracting(RequestOptions::getIdempotencyKey)
                .containsExactly("refund:" + paymentRefundId, "refund:" + paymentRefundId);
    }

    @Test
    void createRefund_WhenOperationsHaveDifferentKeys_ShouldSendDifferentProviderKeys() throws Exception {
        UUID anotherPaymentRefundId = UUID.randomUUID();
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedRefund);

        stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID);
        stripeRefundService.createRefund(anotherPaymentRefundId, PAYMENT_INTENT_ID);

        verify(refundService, times(2)).create(any(RefundCreateParams.class), requestOptionsCaptor.capture());
        assertThat(requestOptionsCaptor.getAllValues())
                .extracting(RequestOptions::getIdempotencyKey)
                .containsExactly("refund:" + paymentRefundId, "refund:" + anotherPaymentRefundId);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void createRefund_WhenPaymentIntentIdIsMissing_ShouldRejectWithoutCallingStripe(String paymentIntentId) {
        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, paymentIntentId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Payment intent ID is required.");

        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void createRefund_WhenPaymentRefundIDIsNull_ShouldRejectWithoutCallingStripe() {
        assertThatThrownBy(() -> stripeRefundService.createRefund(null, PAYMENT_INTENT_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Payment refund is required.");

        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void createRefund_WhenStripeConnectionFails_ShouldPropagateOriginalException() throws Exception {
        var stripeConnectionFailure = new ApiConnectionException("Stripe refund request timed out.");
        mockRefundService();
        when(refundService.create(any(RefundCreateParams.class), any(RequestOptions.class)))
                .thenThrow(stripeConnectionFailure);

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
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

        assertThatThrownBy(() -> stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID))
                .isSameAs(stripeApiFailure);

        verify(refundService).create(any(RefundCreateParams.class), any(RequestOptions.class));
    }

    @Test
    void retrieveStripeRefund_WhenProviderReferenceExists_ShouldReturnSameRefund() throws Exception {
        var expectedRefund = createPendingRefund();
        mockRefundService();
        when(refundService.retrieve(expectedRefund.getId())).thenReturn(expectedRefund);

        var retrievedRefund = stripeRefundService.retrieveStripeRefund(expectedRefund.getId());

        assertThat(retrievedRefund).containsSame(expectedRefund);
        verify(refundService).retrieve(expectedRefund.getId());
        verify(refundService, never()).list(any(RefundListParams.class));
    }

    @Test
    void retrieveStripeRefund_WhenStripeCannotBeReached_ShouldPropagateOriginalException() throws Exception {
        var connectionFailure = new ApiConnectionException("Refund lookup timed out.");
        mockRefundService();
        when(refundService.retrieve("re_missing")).thenThrow(connectionFailure);

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefund("re_missing"))
                .isSameAs(connectionFailure);

        verify(refundService).retrieve("re_missing");
    }

    @Test
    void retrieveStripeRefund_WhenReferenceIsNotFound_ShouldPropagateStripeRejection() throws Exception {
        var missingRefundFailure = new InvalidRequestException("Refund not found.", "id", "req_missing",
                "resource_missing", 404, null);
        mockRefundService();
        when(refundService.retrieve("re_missing")).thenThrow(missingRefundFailure);

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefund("re_missing"))
                .isSameAs(missingRefundFailure);

        verify(refundService).retrieve("re_missing");
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenMetadataMatches_ShouldFilterByPaymentAndReturnRefund() throws Exception {
        var expectedRefund = createRefundWithMetadata("re_matching", Map.of("paymentRefundId", paymentRefundId.toString()));
        mockRefundList(List.of(expectedRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).containsSame(expectedRefund);
        verify(refundService).list(refundListParamsCaptor.capture());
        assertThat(refundListParamsCaptor.getValue().getPaymentIntent()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundListParamsCaptor.getValue().getLimit()).isEqualTo(100L);
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenRefundListIsEmpty_ShouldReturnEmpty() throws Exception {
        mockRefundList(List.of());

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isEmpty();
        verify(refundService).list(any(RefundListParams.class));
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenMetadataIsMissing_ShouldContinueToMatchingRefund() throws Exception {
        var refundWithoutMetadata = createRefundWithMetadata("re_no_metadata", null);
        var expectedRefund = createRefundWithMetadata("re_matching", Map.of("paymentRefundId", paymentRefundId.toString()));
        mockRefundList(List.of(refundWithoutMetadata, expectedRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).containsSame(expectedRefund);
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenKeyIsMissing_ShouldContinueToMatchingRefund() throws Exception {
        var refundWithoutKey = createRefundWithMetadata("re_other_key", Map.of("anotherKey", paymentRefundId.toString()));
        var expectedRefund = createRefundWithMetadata("re_matching", Map.of("paymentRefundId", paymentRefundId.toString()));
        mockRefundList(List.of(refundWithoutKey, expectedRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).containsSame(expectedRefund);
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenValueDiffers_ShouldContinueToMatchingRefund() throws Exception {
        var anotherRefund = createRefundWithMetadata("re_other_value", Map.of("paymentRefundId", UUID.randomUUID().toString()));
        var expectedRefund = createRefundWithMetadata("re_matching", Map.of("paymentRefundId", paymentRefundId.toString()));
        mockRefundList(List.of(anotherRefund, expectedRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).containsSame(expectedRefund);
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenPaymentIntentDiffers_ShouldNotReturnUnrelatedRefund() throws Exception {
        var unrelatedRefund = createRefundWithMetadata("re_other_payment", Map.of("paymentRefundId", paymentRefundId.toString()));
        unrelatedRefund.setPaymentIntent("pi_another_payment");
        mockRefundList(List.of(unrelatedRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isEmpty();
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenNoMetadataMatches_ShouldReturnEmpty() throws Exception {
        var anotherRefund = createRefundWithMetadata("re_other_refund", Map.of("paymentRefundId", UUID.randomUUID().toString()));
        mockRefundList(List.of(anotherRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).isEmpty();
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenCustomKeyMatches_ShouldUseRequestedKey() throws Exception {
        var expectedRefund = createRefundWithMetadata("re_custom_key", Map.of("localRefundId", paymentRefundId.toString()));
        mockRefundList(List.of(expectedRefund));

        var retrievedRefund = stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "localRefundId", paymentRefundId.toString());

        assertThat(retrievedRefund).containsSame(expectedRefund);
    }

    @Test
    void retrieveStripeRefundFromMetadata_WhenStripeListFails_ShouldPropagateOriginalException() throws Exception {
        var stripeFailure = new ApiException("Refund lookup unavailable.", "req_lookup", "api_error", 500, null);
        mockRefundService();
        when(refundService.list(any(RefundListParams.class))).thenThrow(stripeFailure);

        assertThatThrownBy(() -> stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString()))
                .isSameAs(stripeFailure);

        verify(refundService).list(any(RefundListParams.class));
    }

    private void mockRefundList(List<Refund> refunds) throws Exception {
        mockRefundService();
        when(refundService.list(any(RefundListParams.class))).thenReturn(stripeRefundCollection);
        when(stripeRefundCollection.autoPagingIterable()).thenReturn(refunds);
    }

    private Refund createRefundWithMetadata(String providerRefundId, Map<String, String> metadata) {
        var stripeRefund = createPendingRefund();
        stripeRefund.setId(providerRefundId);
        stripeRefund.setMetadata(metadata);
        return stripeRefund;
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
