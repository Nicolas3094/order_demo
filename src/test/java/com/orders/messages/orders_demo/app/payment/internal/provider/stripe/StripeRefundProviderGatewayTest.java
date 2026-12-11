package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderLookup;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;
import com.orders.messages.orders_demo.app.payment.internal.refund.RefundRecoveryRequest;
import com.orders.messages.orders_demo.app.payment.api.RefundReason;
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderRequest;
import com.stripe.param.RefundCreateParams;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.model.Refund;
import com.stripe.service.RefundService;
import com.stripe.service.V1Services;

@ExtendWith(MockitoExtension.class)
class StripeRefundProviderGatewayTest {
    private static final String PROVIDER_REFUND_ID = "re_lookup";
    private static final String PAYMENT_INTENT_ID = "pi_original";

    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private RefundService refundService;

    @Mock
    private StripeRefundService stripeRefundService;

    private StripeRefundProviderGateway stripeRefundProviderGateway;

    @BeforeEach
    void setUp() {
        stripeRefundProviderGateway = new StripeRefundProviderGateway(stripeClient, new StripeAmountConverter(), stripeRefundService);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void lookupRefund_WhenProviderConfirmsMatchingData_ShouldReturnNormalizedResult(RefundStatus refundStatus)
            throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(refundStatus.getName());
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(refundStatus);
        assertThat(refundResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(refundResult.providerPaymentRef()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundResult.amount()).isEqualTo(new BigDecimal("246.00"));
        assertThat(refundResult.currency()).isEqualTo(Currency.MXN);
        assertThat(refundResult.failureReason()).isEqualTo("declined");
        verify(refundService).retrieve(PROVIDER_REFUND_ID);
    }

    @Test
    void lookupRefund_WhenDecimalScaleAndCurrencyCaseDiffer_ShouldAcceptSameValue() throws Exception {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.0"), Currency.MXN);
        var stripeRefund = createStripeRefund();
        stripeRefund.setCurrency("MxN");
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertThat(refundResult.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(refundResult.amount()).isEqualTo(new BigDecimal("246.00"));
        assertThat(refundResult.currency()).isEqualTo(Currency.MXN);
    }

    @Test
    void lookupRefund_WhenProviderReturnsNoObject_ShouldReturnUnknown() throws Exception {
        var refundLookup = createRefundLookup();
        mockStripeRefund(null);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "re_another" })
    void lookupRefund_WhenProviderIdIsMissingOrDoesNotMatch_ShouldReturnUnknown(String providerRefundId) throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setId(providerRefundId);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "pi_another" })
    void lookupRefund_WhenProviderPaymentIntentIsMissingOrDoesNotMatch_ShouldReturnUnknown(String paymentIntentId) throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setPaymentIntent(paymentIntentId);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "usd", "unknown" })
    void lookupRefund_WhenProviderCurrencyIsMissingOrDoesNotMatch_ShouldReturnUnknown(String currency) throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setCurrency(currency);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "created", "unrecognized" })
    void lookupRefund_WhenProviderStatusIsMissingOrDoesNotMatch_ShouldReturnUnknown(String status) throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(status);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @Test
    void lookupRefund_WhenProviderAmountIsMissing_ShouldReturnUnknown() throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setAmount(null);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @ValueSource(longs = { -1L, 0L, 24599L, 24601L })
    void lookupRefund_WhenProviderAmountIsInvalidOrDoesNotMatch_ShouldReturnUnknown(long amount) throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setAmount(amount);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void lookupRefund_WhenFailedRefundHasNoFailureReason_ShouldReturnUnknown(String failureReason) throws Exception {
        var refundLookup = createRefundLookup();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus("failed");
        stripeRefund.setFailureReason(failureReason);
        mockStripeRefund(stripeRefund);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void lookupRefund_WhenLocalRefundReferenceIsMissing_ShouldReturnUnknownWithoutCallingStripe(String providerRefundId) {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, providerRefundId, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.MXN);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void lookupRefund_WhenOriginalPaymentReferenceIsMissing_ShouldReturnUnknownWithoutCallingStripe(String paymentIntentId) {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, paymentIntentId,
                new BigDecimal("246.00"), Currency.MXN);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void lookupRefund_WhenLocalAmountIsMissing_ShouldReturnUnknownWithoutCallingStripe() {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                null, Currency.MXN);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "-1" })
    void lookupRefund_WhenLocalAmountIsNotPositive_ShouldReturnUnknownWithoutCallingStripe(String amount) {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal(amount), Currency.MXN);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void lookupRefund_WhenLocalCurrencyIsMissing_ShouldReturnUnknownWithoutCallingStripe() {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), null);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void lookupRefund_WhenLocalCurrencyIsUnknown_ShouldReturnUnknownWithoutCallingStripe() {
        var refundLookup = new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.UNKNOWN);

        var refundResult = stripeRefundProviderGateway.lookupRefund(refundLookup);

        assertUnknownResult(refundResult);
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "PAYPAL", "NONE" })
    void lookupRefund_WhenProviderIsNotStripe_ShouldRejectWithoutCallingStripe(PaymentProvider provider) {
        var refundLookup = new RefundProviderLookup(provider, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.MXN);

        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

        assertThat(lookupFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund lookup is currently supported only for STRIPE.");
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void lookupRefund_WhenStripeCannotBeReached_ShouldPreserveProviderFailure() throws Exception {
        var refundLookup = createRefundLookup();
        var stripeFailure = new ApiConnectionException("Stripe lookup timed out.");
        mockStripeService();
        when(refundService.retrieve(PROVIDER_REFUND_ID)).thenThrow(stripeFailure);

        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot reconcile Stripe refund.").hasCause(stripeFailure);
    }

    @Test
    void lookupRefund_WhenStripeReturnsNotFound_ShouldReportErrorInsteadOfRefundFailure() throws Exception {
        var refundLookup = createRefundLookup();
        var stripeFailure = new InvalidRequestException("Refund not found.", "id", "req_missing",
                "resource_missing", 404, null);
        mockStripeService();
        when(refundService.retrieve(PROVIDER_REFUND_ID)).thenThrow(stripeFailure);

        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

        assertThat(lookupFailure).isInstanceOf(PaymentProviderException.class).hasCause(stripeFailure);
    }

    @Test
    void lookupRefund_WhenTransactionIsActive_ShouldRejectBeforeCallingStripe() {
        var refundLookup = createRefundLookup();
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(refundLookup));

            assertThat(lookupFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Refund provider lookup must run outside a database transaction.");
            verifyNoInteractions(stripeClient, stripeV1Services, refundService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
    }

    @Test
    void lookupRefund_WhenLookupIsNull_ShouldRejectBeforeCallingStripe() {
        Throwable lookupFailure = catchThrowable(() -> stripeRefundProviderGateway.lookupRefund(null));

        assertThat(lookupFailure).isInstanceOf(NullPointerException.class).hasMessage("Refund lookup is required.");
        verifyNoInteractions(stripeClient, stripeV1Services, refundService);
    }

    @Test
    void provider_WhenCalled_ShouldReturnStripe() {
        var paymentProvider = stripeRefundProviderGateway.provider();

        assertThat(paymentProvider).isEqualTo(PaymentProvider.STRIPE);
        verifyNoInteractions(stripeClient, stripeRefundService);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void recoverRefund_WhenMetadataMatches_ShouldReturnExistingRefundWithoutCreatingAnother(boolean canRetryCreation)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, canRetryCreation);
        var existingStripeRefund = createStripeRefund();
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString()))
                .thenReturn(Optional.of(existingStripeRefund));

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertNormalizedRefundResult(refundProviderResult, RefundStatus.SUCCEEDED);
        verify(stripeRefundService).retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());
        verify(stripeRefundService, never()).createRefund(paymentRefundId, PAYMENT_INTENT_ID);
        verifyNoMoreInteractions(stripeRefundService);
        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void recoverRefund_WhenExistingRefundHasSupportedStatus_ShouldPreserveProviderOutcome(RefundStatus refundStatus)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, false);
        var existingStripeRefund = createStripeRefund();
        existingStripeRefund.setStatus(refundStatus.getName());
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString()))
                .thenReturn(Optional.of(existingStripeRefund));

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertNormalizedRefundResult(refundProviderResult, refundStatus);
        verify(stripeRefundService, never()).createRefund(paymentRefundId, PAYMENT_INTENT_ID);
        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void recoverRefund_WhenNoMatchAndCreationIsAllowed_ShouldCreateUsingSameLocalRefundId(RefundStatus refundStatus)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        var createdStripeRefund = createStripeRefund();
        createdStripeRefund.setStatus(refundStatus.getName());
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString())).thenReturn(Optional.empty());
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID)).thenReturn(createdStripeRefund);

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertNormalizedRefundResult(refundProviderResult, refundStatus);
        var stripeRefundOperations = inOrder(stripeRefundService);
        stripeRefundOperations.verify(stripeRefundService).retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());
        stripeRefundOperations.verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID);
        verifyNoMoreInteractions(stripeRefundService);
        verifyNoInteractions(stripeClient);
    }

    @Test
    void recoverRefund_WhenNoMatchAndCreationIsNotAllowed_ShouldReturnUnknownWithoutCreatingRefund() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, false);
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString())).thenReturn(Optional.empty());

        var refundProviderResult = stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest);

        assertUnknownResult(refundProviderResult);
        verify(stripeRefundService).retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString());
        verifyNoMoreInteractions(stripeRefundService);
        verifyNoInteractions(stripeClient);
    }

    @Test
    void recoverRefund_WhenMetadataLookupFails_ShouldPreserveFailureWithoutCreatingRefund() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        var stripeFailure = new ApiConnectionException("Stripe lookup timed out.");
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString())).thenThrow(stripeFailure);

        Throwable recoveryFailure = catchThrowable(() -> stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe refund.").hasCause(stripeFailure);
        verify(stripeRefundService, never()).createRefund(paymentRefundId, PAYMENT_INTENT_ID);
    }

    @Test
    void recoverRefund_WhenCreationFails_ShouldPreserveProviderFailure() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        var stripeFailure = new ApiConnectionException("Stripe creation timed out.");
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString())).thenReturn(Optional.empty());
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID)).thenThrow(stripeFailure);

        Throwable recoveryFailure = catchThrowable(() -> stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe refund.").hasCause(stripeFailure);
        verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID);
    }

    @Test
    void recoverRefund_WhenMetadataLookupReportsProviderFailure_ShouldPreserveCauseWithoutRetryingCreation()
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundRecoveryRequest = new RefundRecoveryRequest(paymentRefundId, PAYMENT_INTENT_ID, true);
        var providerFailure = new PaymentProviderException("Cannot list provider refunds.");
        when(stripeRefundService.retrieveStripeRefundFromMetadata(
                PAYMENT_INTENT_ID, "paymentRefundId", paymentRefundId.toString())).thenThrow(providerFailure);

        Throwable recoveryFailure = catchThrowable(() -> stripeRefundProviderGateway.recoverRefund(refundRecoveryRequest));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe refund.").hasCause(providerFailure);
        verify(stripeRefundService, never()).createRefund(paymentRefundId, PAYMENT_INTENT_ID);
    }

    @ParameterizedTest
    @CsvSource({
            "DUPLICATE,DUPLICATE",
            "FRAUDULENT,FRAUDULENT",
            "REQUESTED_BY_CUSTOMER,REQUESTED_BY_CUSTOMER"
    })
    void createRefund_WhenReasonIsProvided_ShouldSendMappedStripeReason(
            RefundReason refundReason, RefundCreateParams.Reason stripeReason) throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, refundReason);
        var stripeRefund = createStripeRefund();
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, stripeReason)).thenReturn(stripeRefund);

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertNormalizedRefundResult(refundProviderResult, RefundStatus.SUCCEEDED);
        verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID, stripeReason);
        verifyNoMoreInteractions(stripeRefundService);
        verifyNoInteractions(stripeClient);
    }

    @Test
    void createRefund_WhenReasonIsAbsent_ShouldSendNullReason() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        var stripeRefund = createStripeRefund();
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, null)).thenReturn(stripeRefund);

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertNormalizedRefundResult(refundProviderResult, RefundStatus.SUCCEEDED);
        verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID, null);
        verifyNoMoreInteractions(stripeRefundService);
        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "CREATED", "UNKNOWN" }, mode = EnumSource.Mode.EXCLUDE)
    void createRefund_WhenProviderReturnsSupportedStatus_ShouldPreserveNormalizedOutcome(RefundStatus refundStatus)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(refundStatus.getName());
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, null)).thenReturn(stripeRefund);

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertNormalizedRefundResult(refundProviderResult, refundStatus);
        verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID, null);
        verifyNoMoreInteractions(stripeRefundService);
        verifyNoInteractions(stripeClient);
    }

    @Test
    void createRefund_WhenConnectionFails_ShouldPreserveCauseInsteadOfReturningFailedStatus() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, RefundReason.DUPLICATE);
        var stripeFailure = new ApiConnectionException("Stripe creation timed out.");
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, RefundCreateParams.Reason.DUPLICATE))
                .thenThrow(stripeFailure);

        Throwable creationFailure = catchThrowable(() -> stripeRefundProviderGateway.createRefund(refundProviderRequest));

        assertThat(creationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Refunding error with Stripe.").hasCause(stripeFailure);
        verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID, RefundCreateParams.Reason.DUPLICATE);
        verifyNoMoreInteractions(stripeRefundService);
    }

    @Test
    void createRefund_WhenStripeRejectsRequest_ShouldPreserveProviderCause() throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        var stripeFailure = new InvalidRequestException("Already refunded.", "payment_intent", "req_refund",
                "charge_already_refunded", 400, null);
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, null)).thenThrow(stripeFailure);

        Throwable creationFailure = catchThrowable(() -> stripeRefundProviderGateway.createRefund(refundProviderRequest));

        assertThat(creationFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Refunding error with Stripe.").hasCause(stripeFailure);
        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @ValueSource(strings = { "unrecognized_status", "future_provider_status" })
    void createRefund_WhenProviderStatusIsUnsupported_ShouldReturnUnknownWithoutInventingFailure(String providerStatus)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var refundProviderRequest = new RefundProviderRequest(paymentRefundId, PAYMENT_INTENT_ID, null);
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(providerStatus);
        when(stripeRefundService.createRefund(paymentRefundId, PAYMENT_INTENT_ID, null)).thenReturn(stripeRefund);

        var refundProviderResult = stripeRefundProviderGateway.createRefund(refundProviderRequest);

        assertThat(refundProviderResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(refundProviderResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        verify(stripeRefundService).createRefund(paymentRefundId, PAYMENT_INTENT_ID, null);
        verifyNoMoreInteractions(stripeRefundService);
    }

    private void assertNormalizedRefundResult(RefundProviderResult refundProviderResult, RefundStatus refundStatus) {
        assertThat(refundProviderResult.status()).isEqualTo(refundStatus);
        assertThat(refundProviderResult.providerRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(refundProviderResult.providerPaymentRef()).isEqualTo(PAYMENT_INTENT_ID);
        assertThat(refundProviderResult.amount()).isEqualByComparingTo("246.00");
        assertThat(refundProviderResult.currency()).isEqualTo(Currency.MXN);
        assertThat(refundProviderResult.failureReason()).isEqualTo("declined");
    }

    private void assertUnknownResult(RefundProviderResult refundResult) {
        assertThat(refundResult.status()).isEqualTo(RefundStatus.UNKNOWN);
        assertThat(refundResult.providerRefundId()).isNull();
        assertThat(refundResult.providerPaymentRef()).isNull();
        assertThat(refundResult.amount()).isNull();
        assertThat(refundResult.currency()).isNull();
        assertThat(refundResult.failureReason()).isNull();
    }

    private RefundProviderLookup createRefundLookup() {
        return new RefundProviderLookup(PaymentProvider.STRIPE, PROVIDER_REFUND_ID, PAYMENT_INTENT_ID,
                new BigDecimal("246.00"), Currency.MXN);
    }

    private Refund createStripeRefund() {
        var stripeRefund = new Refund();
        stripeRefund.setId(PROVIDER_REFUND_ID);
        stripeRefund.setPaymentIntent(PAYMENT_INTENT_ID);
        stripeRefund.setAmount(24600L);
        stripeRefund.setCurrency("mxn");
        stripeRefund.setStatus("succeeded");
        stripeRefund.setFailureReason("declined");
        return stripeRefund;
    }

    private void mockStripeRefund(Refund stripeRefund) throws Exception {
        mockStripeService();
        when(refundService.retrieve(PROVIDER_REFUND_ID)).thenReturn(stripeRefund);
    }

    private void mockStripeService() {
        when(stripeClient.v1()).thenReturn(stripeV1Services);
        when(stripeV1Services.refunds()).thenReturn(refundService);
    }
}
