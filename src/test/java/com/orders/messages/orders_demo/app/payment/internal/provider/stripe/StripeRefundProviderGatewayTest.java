package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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

    private StripeRefundProviderGateway stripeRefundProviderGateway;

    @BeforeEach
    void setUp() {
        stripeRefundProviderGateway = new StripeRefundProviderGateway(stripeClient, new StripeAmountConverter());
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
