package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.payment.internal.refund.PaymentRefundTransitionService;

@ExtendWith(MockitoExtension.class)
class StripeWebhookServiceTest {
    private static final String WEBHOOK_SECRET = "whsec_test_webhook";
    private static final String CHECKOUT_ID = "cs_test_expired";
    private static final String PROVIDER_REF = "pi_test_success";
    private static final BigDecimal PAYMENT_AMOUNT = new BigDecimal("246.00");

    @Mock
    private StripeProperties stripeProperties;
    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Mock
    private StripeAmountConverter stripeAmountConverter;

    @Mock
    private PaymentRefundTransitionService paymentRefundTransitionService;

    @InjectMocks
    private StripeWebhookService stripeWebhookService;

    /*
     * SUCCEEDED
     */

    @Test
    void handleWebhookEvent_WhenSucceededPaymentMatchesStoredAttempt_ShouldMarkPaymentAsSucceeded() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeAmountConverter.toMinorUnits(PAYMENT_AMOUNT, Currency.MXN)).thenReturn(24600L);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptRepository).findById(paymentId);
        verify(stripeAmountConverter).toMinorUnits(PAYMENT_AMOUNT, Currency.MXN);
        verify(paymentAttemptTransitionService).markAsSucceeded(orderId, paymentId, PROVIDER_REF);
        verifyNoMoreInteractions(paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenCurrencyUsesLowercase_ShouldAcceptMatchingCurrency() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).put("currency", "mxn");
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeAmountConverter.toMinorUnits(PAYMENT_AMOUNT, Currency.MXN)).thenReturn(24600L);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptTransitionService).markAsSucceeded(orderId, paymentId, PROVIDER_REF);
    }

    @Test
    void handleWebhookEvent_WhenSuccessNotificationIsRepeated_ShouldDelegateToIdempotentTransition() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeAmountConverter.toMinorUnits(PAYMENT_AMOUNT, Currency.MXN)).thenReturn(24600L);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);
        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptTransitionService, times(2)).markAsSucceeded(orderId, paymentId, PROVIDER_REF);
    }

    @Test
    void handleWebhookEvent_WhenSignatureIsInvalid_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, "whsec_another_secret");
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookSignatureException.class)
                .hasMessage("Invalid webhook signature.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenSignatureTimestampIsExpired_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET,
                Instant.now().minusSeconds(3600).getEpochSecond());
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookSignatureException.class)
                .hasMessage("Invalid webhook signature.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenEventTypeIsNotHandled_ShouldIgnoreWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        webhookEvent.put("type", "customer.created");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenEventDataCannotBeDeserialized_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        webhookEvent.put("api_version", "2017-01-27");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Stripe event data could not be deserialized.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenSucceededEventDoesNotContainPaymentIntent_ShouldRejectWithoutEffects()
            throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        paymentIntentData(webhookEvent).put("object", "customer");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Expected a PaymentIntent for payment_intent.succeeded.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenPaymentAttemptMetadataIsMissing_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.remove("paymentAttemptId");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a paymentAttemptId.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenPaymentAttemptMetadataIsBlank_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", " ");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a paymentAttemptId.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenPaymentAttemptMetadataIsNotUuid_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = succeededPaymentEvent(UUID.randomUUID());
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", "invalid-uuid");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook paymentAttemptId must be a valid UUID.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenPaymentAttemptDoesNotExist_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(PaymentNotFoundException.class);
        verify(paymentAttemptRepository).findById(paymentId);
        verifyNoInteractions(stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenPaymentProviderIsNotStripe_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.PAYPAL);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment attempt does not belong to Stripe.");
        verifyNoInteractions(stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenReceivedAmountDoesNotMatch_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).put("amount_received", 24500L);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeAmountConverter.toMinorUnits(PAYMENT_AMOUNT, Currency.MXN)).thenReturn(24600L);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment attempt does not match with registered amount and/or currency.");
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenReceivedCurrencyDoesNotMatch_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        paymentIntentData(webhookEvent).put("currency", "usd");
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeAmountConverter.toMinorUnits(PAYMENT_AMOUNT, Currency.MXN)).thenReturn(24600L);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment attempt does not match with registered amount and/or currency.");
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenTransitionFails_ShouldPropagateFailure() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = succeededPaymentEvent(paymentId);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeAmountConverter.toMinorUnits(PAYMENT_AMOUNT, Currency.MXN)).thenReturn(24600L);
        var transitionFailure = new InvalidPaymentStateException("Payment is cancelled.");
        when(paymentAttemptTransitionService.markAsSucceeded(orderId, paymentId, PROVIDER_REF))
                .thenThrow(transitionFailure);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isSameAs(transitionFailure);
        verify(paymentAttemptTransitionService).markAsSucceeded(orderId, paymentId, PROVIDER_REF);
        verifyNoMoreInteractions(paymentAttemptTransitionService);
    }

    /*
     * EXPIRED
     */

    @Test
    void handleWebhookEvent_WhenMatchingCheckoutExpires_ShouldDelegateLocalCancellation() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
        verifyNoMoreInteractions(paymentAttemptTransitionService);
        verifyNoInteractions(stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenExpirationIsRepeated_ShouldDelegateToIdempotentCancellation() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);
        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptTransitionService, times(2)).markAsCancelled(orderId, paymentId);
        verifyNoInteractions(stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenExpiredCheckoutDoesNotMatchStoredId_ShouldRejectWithoutCancelling() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        paymentIntentData(webhookEvent).put("id", "cs_another_checkout");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Checkout session does not match the payment attempt.");
        verifyNoInteractions(paymentAttemptTransitionService, stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenExpiredEventContainsPaymentIntent_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        paymentIntentData(webhookEvent).put("object", "payment_intent");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Expected a Session for checkout.session.expired.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenExpiredEventCannotBeDeserialized_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        webhookEvent.put("api_version", "2017-01-27");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Stripe event data could not be deserialized.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void handleWebhookEvent_WhenExpiredPaymentMetadataIsMissingOrBlank_ShouldRejectWithoutEffects(String metadataValue)
            throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", metadataValue);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a paymentAttemptId.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenExpiredSessionMetadataObjectIsAbsent_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        paymentIntentData(webhookEvent).remove("metadata");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a paymentAttemptId.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenExpiredPaymentMetadataIsInvalidUuid_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentAttemptId", "invalid-uuid");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook paymentAttemptId must be a valid UUID.");
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenExpiredPaymentDoesNotExist_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(paymentAttemptTransitionService, stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenExpiredPaymentBelongsToAnotherProvider_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.PAYPAL);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment attempt does not belong to Stripe.");
        verifyNoInteractions(paymentAttemptTransitionService, stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenExpirationCancellationFails_ShouldPropagateFailure() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = expiredCheckoutEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        var cancellationFailure = new InvalidPaymentStateException("Payment already succeeded.");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId)).thenThrow(cancellationFailure);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isSameAs(cancellationFailure);
        verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
        verifyNoInteractions(stripeAmountConverter);
    }

    /*
     * async_payment_failed
     */

    @Test
    void handleWebhookEvent_WhenMatchingAsyncPaymentFails_ShouldDelegateFailure() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = failedAsyncEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptTransitionService).markAsFailed(
                orderId,
                paymentId,
                402,
                "Stripe asynchronous payment failed.");
        verifyNoMoreInteractions(paymentAttemptTransitionService);
        verifyNoInteractions(stripeAmountConverter);

    }

    @Test
    void handleWebhookEvent_WhenAsyncFailureIsRepeated_ShouldDelegateSameFailureDetails() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = failedAsyncEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);
        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentAttemptTransitionService, times(2)).markAsFailed(
                orderId, paymentId, 402, "Stripe asynchronous payment failed.");
        verifyNoMoreInteractions(paymentAttemptTransitionService);
        verifyNoInteractions(stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenAsyncFailureSessionDoesNotMatch_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = failedAsyncEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        paymentIntentData(webhookEvent).put("id", "cs_another_checkout");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Checkout session does not match the payment attempt.");
        verifyNoInteractions(paymentAttemptTransitionService, stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenAsyncFailureDoesNotContainSession_ShouldRejectWithoutEffects() throws Exception {
        var webhookEvent = failedAsyncEvent(UUID.randomUUID(), CHECKOUT_ID);
        paymentIntentData(webhookEvent).put("object", "payment_intent");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(IllegalStateException.class)
                .hasMessage("Expected a Session for checkout.session.async_payment_failed.");
        verifyNoInteractions(paymentAttemptRepository, paymentAttemptTransitionService, stripeAmountConverter);
    }

    @Test
    void handleWebhookEvent_WhenAsyncFailureTransitionFails_ShouldPropagateFailure() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        var webhookEvent = failedAsyncEvent(paymentId, CHECKOUT_ID);
        var persistedPayment = createPaymentAttempt(paymentId, orderId, PaymentProvider.STRIPE);
        var transitionFailure = new InvalidPaymentStateException("Payment already succeeded.");
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(paymentAttemptTransitionService.markAsFailed(orderId, paymentId, 402,
                "Stripe asynchronous payment failed.")).thenThrow(transitionFailure);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isSameAs(transitionFailure);
        verify(paymentAttemptTransitionService).markAsFailed(orderId, paymentId, 402,
                "Stripe asynchronous payment failed.");
        verifyNoInteractions(stripeAmountConverter);
    }

    private ObjectNode paymentIntentData(ObjectNode webhookEvent) {
        return (ObjectNode) webhookEvent.at("/data/object");
    }

    @ParameterizedTest
    @ValueSource(strings = { "refund.created", "refund.updated", "refund.failed" })
    void handleWebhookEvent_WhenRefundMetadataObjectIsAbsent_ShouldRejectWithoutEffects(String eventType)
            throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), eventType);
        ObjectNode stripeRefund = (ObjectNode) webhookEvent.at("/data/object");
        stripeRefund.remove("metadata");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must exists.");
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository, paymentAttemptTransitionService,
                stripeAmountConverter);
    }

    @ParameterizedTest
    @ValueSource(strings = { "refund.created", "refund.updated", "refund.failed" })
    void handleWebhookEvent_WhenRefundMetadataObjectIsNull_ShouldRejectWithoutEffects(String eventType)
            throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), eventType);
        ObjectNode stripeRefund = (ObjectNode) webhookEvent.at("/data/object");
        stripeRefund.putNull("metadata");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must exists.");
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository, paymentAttemptTransitionService,
                stripeAmountConverter);
    }

    @ParameterizedTest
    @ValueSource(strings = { "refund.created", "refund.updated", "refund.failed" })
    void handleWebhookEvent_WhenRefundMetadataKeyIsAbsent_ShouldRejectWithoutEffects(String eventType)
            throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), eventType);
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.remove("paymentRefundId");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a 'paymentRefundId'.");
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository, paymentAttemptTransitionService,
                stripeAmountConverter);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void handleWebhookEvent_WhenRefundMetadataValueIsMissingOrBlank_ShouldRejectWithoutEffects(String paymentRefundId)
            throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), "refund.created");
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentRefundId", paymentRefundId);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook metadata must contain a 'paymentRefundId'.");
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository, paymentAttemptTransitionService,
                stripeAmountConverter);
    }

    @ParameterizedTest
    @ValueSource(strings = { "not-a-uuid", "re_test_refund", "550e8400-e29b-41d4-a716-44665544000z" })
    void handleWebhookEvent_WhenRefundMetadataUuidIsInvalid_ShouldRejectAndPreserveCause(String paymentRefundId)
            throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), "refund.created");
        ObjectNode metadata = (ObjectNode) webhookEvent.at("/data/object/metadata");
        metadata.put("paymentRefundId", paymentRefundId);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook 'paymentRefundId' must be a valid UUID.")
                .hasCauseInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository, paymentAttemptTransitionService,
                stripeAmountConverter);
    }

    @ParameterizedTest
    @ValueSource(strings = { "refund.created", "refund.updated", "refund.failed" })
    void handleWebhookEvent_WhenRefundMetadataUuidIsValid_ShouldDelegateWithLocalRefundId(String eventType)
            throws Exception {
        UUID paymentRefundId = UUID.randomUUID();
        var webhookEvent = refundEvent(paymentRefundId, eventType);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);
        when(stripeAmountConverter.toMajorUnits(24600L, "mxn")).thenReturn(new BigDecimal("246.00"));

        stripeWebhookService.handleWebhookEvent(payload, signatureHeader);

        verify(paymentRefundTransitionService).transitionRefundState(
                argThat(refundResult -> "re_test_refund".equals(refundResult.providerRefundId())
                        && "pi_test_success".equals(refundResult.providerPaymentRef())
                        && refundResult.amount().compareTo(new BigDecimal("246.00")) == 0
                        && refundResult.currency() == Currency.MXN),
                eq(paymentRefundId));
        verify(stripeAmountConverter).toMajorUnits(24600L, "mxn");
        verifyNoInteractions(paymentAttemptRepository, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @ValueSource(strings = { "refund.created", "refund.updated", "refund.failed" })
    void handleWebhookEvent_WhenRefundAmountIsMissing_ShouldRejectBeforeConvertingOrChangingState(String eventType)
            throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), eventType);
        ((ObjectNode) webhookEvent.at("/data/object")).remove("amount");
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund amount is required.");
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository,
                paymentAttemptTransitionService, stripeAmountConverter);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void handleWebhookEvent_WhenRefundCurrencyIsMissingOrBlank_ShouldRejectBeforeConvertingOrChangingState(
            String currency) throws Exception {
        var webhookEvent = refundEvent(UUID.randomUUID(), "refund.updated");
        ((ObjectNode) webhookEvent.at("/data/object")).put("currency", currency);
        String payload = webhookEvent.toString();
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET);
        when(stripeProperties.webhookSecret()).thenReturn(WEBHOOK_SECRET);

        Throwable webhookFailure = catchThrowable(
                () -> stripeWebhookService.handleWebhookEvent(payload, signatureHeader));

        assertThat(webhookFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Refund currency is required.");
        verifyNoInteractions(paymentRefundTransitionService, paymentAttemptRepository,
                paymentAttemptTransitionService, stripeAmountConverter);
    }

    private PaymentAttemptEntity createPaymentAttempt(UUID paymentId, UUID orderId, PaymentProvider provider) {
        return PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(provider)
                .amount(PAYMENT_AMOUNT)
                .currency(Currency.MXN)
                .status(PaymentStatus.PROCESSING)
                .providerCheckoutId(CHECKOUT_ID)
                .checkoutUrl("https://checkout.stripe.test/local")
                .idempotencyKey("checkout-key")
                .build();
    }
}
