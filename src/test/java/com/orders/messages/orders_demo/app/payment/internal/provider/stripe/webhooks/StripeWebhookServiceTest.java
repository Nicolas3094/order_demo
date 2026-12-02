package com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.*;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.signPayload;
import static com.orders.messages.orders_demo.app.payment.internal.provider.stripe.webhooks.StripeWebhookFixtures.succeededPaymentEvent;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookSignatureException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeAmountConverter;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeProperties;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

@ExtendWith(MockitoExtension.class)
class StripeWebhookServiceTest {
    private static final String WEBHOOK_SECRET = "whsec_test_webhook";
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

    @InjectMocks
    private StripeWebhookService stripeWebhookService;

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
        String signatureHeader = signPayload(payload, WEBHOOK_SECRET, Instant.now().minusSeconds(3600).getEpochSecond());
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
    void handleWebhookEvent_WhenSucceededEventDoesNotContainPaymentIntent_ShouldRejectWithoutEffects() throws Exception {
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

        assertThat(webhookFailure).isInstanceOf(NullPointerException.class);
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

        assertThat(webhookFailure).isInstanceOf(PaymentNotFoundException.class);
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

        assertThat(webhookFailure).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(paymentAttemptRepository, stripeAmountConverter, paymentAttemptTransitionService);
    }

    @Test
    void handleWebhookEvent_WhenPaymentAttemptDoesNotExist_ShouldRejectWithoutEffects() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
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

    private ObjectNode paymentIntentData(ObjectNode webhookEvent) {
        return (ObjectNode) webhookEvent.at("/data/object");
    }

    private PaymentAttemptEntity createPaymentAttempt(UUID paymentId, UUID orderId, PaymentProvider provider) {
        return PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(provider)
                .amount(PAYMENT_AMOUNT)
                .currency(Currency.MXN)
                .status(PaymentStatus.PROCESSING)
                .idempotencyKey("checkout-key")
                .build();
    }
}
