package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.Locale;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;
import com.stripe.StripeClient;
import com.stripe.exception.ApiConnectionException;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.service.CheckoutService;
import com.stripe.service.V1Services;
import com.stripe.service.checkout.SessionService;

@ExtendWith(MockitoExtension.class)
class StripeCheckoutServiceTest {
    private static final String SUCCESS_URL = "http://localhost:3000/checkout/success";
    private static final String CANCEL_URL = "http://localhost:3000/checkout/cancel";

    @Mock
    private StripeClient stripeClient;
    @Mock
    private V1Services stripeV1Services;
    @Mock
    private CheckoutService checkoutService;
    @Mock
    private SessionService sessionService;

    private StripeCheckoutService stripeCheckoutService;

    @BeforeEach
    void setUp() {
        stripeCheckoutService = createCheckoutService(SUCCESS_URL, CANCEL_URL);
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = { "UNKNOWN" })
    void createCheckoutSession_ShouldSendStoredTotalCurrencyAndLocalReference(Currency currency) throws Exception {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"), currency);
        var expectedCheckoutSession = createSession("cs_test_local", "https://checkout.stripe.test/local");
        mockSessionService();
        when(sessionService.create(any(SessionCreateParams.class), any(RequestOptions.class)))
                .thenReturn(expectedCheckoutSession);

        var stripeCheckoutResponse = stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest);

        assertThat(stripeCheckoutResponse.sessionId()).isEqualTo(expectedCheckoutSession.getId());
        assertThat(stripeCheckoutResponse.checkoutUrl()).isEqualTo(expectedCheckoutSession.getUrl());
        var sessionParamsCaptor = ArgumentCaptor.forClass(SessionCreateParams.class);
        var requestOptionsCaptor = ArgumentCaptor.forClass(RequestOptions.class);
        verify(sessionService).create(sessionParamsCaptor.capture(), requestOptionsCaptor.capture());
        var sessionParams = sessionParamsCaptor.getValue();
        assertThat(sessionParams.getMode()).isEqualTo(SessionCreateParams.Mode.PAYMENT);
        assertThat(sessionParams.getSuccessUrl()).isEqualTo(SUCCESS_URL);
        assertThat(sessionParams.getCancelUrl()).isEqualTo(CANCEL_URL);
        assertThat(sessionParams.getClientReferenceId()).isEqualTo(stripeCheckoutRequest.paymentAttemptId().toString());
        assertThat(sessionParams.getMetadata()).containsEntry("paymentAttemptId",
                stripeCheckoutRequest.paymentAttemptId().toString());
        assertThat(sessionParams.getPaymentIntentData().getMetadata())
                .containsEntry("paymentAttemptId", stripeCheckoutRequest.paymentAttemptId().toString());
        assertThat(sessionParams.getLineItems()).hasSize(1);
        var lineItem = sessionParams.getLineItems().getFirst();
        assertThat(lineItem.getQuantity()).isEqualTo(1L);
        assertThat(lineItem.getPriceData().getUnitAmount()).isEqualTo(15050L);
        assertThat(lineItem.getPriceData().getCurrency()).isEqualTo(currency.name().toLowerCase(Locale.ROOT));
        assertThat(lineItem.getPriceData().getProductData().getName()).isEqualTo("Order payment");
        assertThat(requestOptionsCaptor.getValue().getIdempotencyKey())
                .isEqualTo("checkout-session:" + stripeCheckoutRequest.paymentAttemptId());
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "1.234", "92233720368547758.08" })
    void createCheckoutSession_WhenAmountIsInvalid_ShouldRejectBeforeCallingStripe(String amount) {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal(amount), Currency.MXN);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(stripeClient);
    }

    @Test
    void createCheckoutSession_WhenRequestIsNull_ShouldRejectBeforeCallingStripe() {
        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(null))
                .isInstanceOf(NullPointerException.class).hasMessage("Checkout request is required.");

        verifyNoInteractions(stripeClient);
    }

    @Test
    void createCheckoutSession_WhenAttemptIdIsNull_ShouldRejectBeforeCallingStripe() {
        var stripeCheckoutRequest = new StripeCheckoutRequest(null, new BigDecimal("150.50"), Currency.MXN);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(NullPointerException.class).hasMessage("Payment attempt ID is required.");

        verifyNoInteractions(stripeClient);
    }

    @Test
    void createCheckoutSession_WhenAmountIsNull_ShouldRejectBeforeCallingStripe() {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), null, Currency.MXN);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(NullPointerException.class).hasMessage("Amount is required.");

        verifyNoInteractions(stripeClient);
    }

    @Test
    void createCheckoutSession_WhenCurrencyIsNull_ShouldRejectBeforeCallingStripe() {
        var stripeCheckoutRequest = new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"), null);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(NullPointerException.class).hasMessage("Currency is required.");

        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void createCheckoutSession_WhenSuccessUrlIsMissing_ShouldRejectBeforeCallingStripe(String successUrl) {
        stripeCheckoutService = createCheckoutService(successUrl, CANCEL_URL);
        var stripeCheckoutRequest = createValidCheckoutRequest();

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("payments.stripe.success-url is required to create Checkout sessions.");

        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " ")
    void createCheckoutSession_WhenCancelUrlIsMissing_ShouldRejectBeforeCallingStripe(String cancelUrl) {
        stripeCheckoutService = createCheckoutService(SUCCESS_URL, cancelUrl);
        var stripeCheckoutRequest = createValidCheckoutRequest();

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("payments.stripe.cancel-url is required to create Checkout sessions.");

        verifyNoInteractions(stripeClient);
    }

    @ParameterizedTest
    @CsvSource(value = { "NULL, https://checkout.stripe.test/local", "cs_test_local, NULL" }, nullValues = "NULL")
    void createCheckoutSession_WhenStripeResponseIsIncomplete_ShouldReject(String sessionId, String checkoutUrl)
            throws Exception {
        var stripeCheckoutRequest = createValidCheckoutRequest();
        mockSessionService();
        when(sessionService.create(any(SessionCreateParams.class), any(RequestOptions.class)))
                .thenReturn(createSession(sessionId, checkoutUrl));

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Stripe did not return a Checkout session ID and URL.");
    }

    @Test
    void createCheckoutSession_WhenConnectionFails_ShouldPropagateWithoutRetrying() throws Exception {
        var stripeCheckoutRequest = createValidCheckoutRequest();
        var connectionFailure = new ApiConnectionException("Stripe connection timed out.");
        mockSessionService();
        when(sessionService.create(any(SessionCreateParams.class), any(RequestOptions.class)))
                .thenThrow(connectionFailure);

        assertThatThrownBy(() -> stripeCheckoutService.createCheckoutSession(stripeCheckoutRequest))
                .isSameAs(connectionFailure);

        verify(sessionService).create(any(SessionCreateParams.class), any(RequestOptions.class));
    }

    private StripeCheckoutService createCheckoutService(String successUrl, String cancelUrl) {
        return new StripeCheckoutService(stripeClient,
                new StripeProperties("sk_test_local", "whsec_test_local", successUrl, cancelUrl),
                new StripeAmountConverter());
    }

    private StripeCheckoutRequest createValidCheckoutRequest() {
        return new StripeCheckoutRequest(UUID.randomUUID(), new BigDecimal("150.50"), Currency.MXN);
    }

    private void mockSessionService() {
        when(stripeClient.v1()).thenReturn(stripeV1Services);
        when(stripeV1Services.checkout()).thenReturn(checkoutService);
        when(checkoutService.sessions()).thenReturn(sessionService);
    }

    private Session createSession(String sessionId, String checkoutUrl) {
        var checkoutSession = new Session();
        checkoutSession.setId(sessionId);
        checkoutSession.setUrl(checkoutUrl);
        return checkoutSession;
    }
}
