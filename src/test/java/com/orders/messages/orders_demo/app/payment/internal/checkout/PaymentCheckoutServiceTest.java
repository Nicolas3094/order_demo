package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.CreatePaymentAttemptRequest;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.creation.PaymentAttemptCreationService;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.stripe.exception.ApiConnectionException;

@ExtendWith(MockitoExtension.class)
class PaymentCheckoutServiceTest {
    @Mock
    private PaymentAttemptCreationService paymentCreationService;
    @Mock
    private PaymentCheckoutStateService checkoutStateService;
    @Mock
    private StripeCheckoutService stripeCheckoutService;
    @InjectMocks
    private PaymentCheckoutService paymentCheckoutService;

    private UUID orderId;
    private UUID paymentId;
    private CreatePaymentAttemptRequest createPaymentRequest;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
        createPaymentRequest = new CreatePaymentAttemptRequest(PaymentProvider.STRIPE, UUID.randomUUID().toString());
    }

    @Test
    void createCheckout_ShouldPassStoredSnapshotToStripeAndReturnPersistedAssociation() throws Exception {
        mockPreparedPayment(null, null);
        var stripeCheckoutResponse = new StripeCheckoutResponse("cs_test_local", "https://checkout.stripe.test/local");
        var expectedCheckoutResponse = new PaymentCheckoutResponse(paymentId, PaymentProvider.STRIPE,
                stripeCheckoutResponse.sessionId(), stripeCheckoutResponse.checkoutUrl());
        when(stripeCheckoutService.createCheckoutSession(any())).thenReturn(stripeCheckoutResponse);
        when(checkoutStateService.associateCheckout(orderId, paymentId, PaymentProvider.STRIPE,
                stripeCheckoutResponse.sessionId(), stripeCheckoutResponse.checkoutUrl()))
                .thenReturn(expectedCheckoutResponse);

        var actualCheckoutResponse = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);

        assertThat(actualCheckoutResponse).isSameAs(expectedCheckoutResponse);
        verify(stripeCheckoutService).createCheckoutSession(new StripeCheckoutRequest(paymentId,
                new BigDecimal("247.00"), Currency.USD));
    }

    @Test
    void createCheckout_WhenCheckoutAlreadyExists_ShouldReturnStoredAssociationWithoutCallingStripe() throws Exception {
        mockPreparedPayment("cs_test_existing", "https://checkout.stripe.test/existing");

        var checkoutResponse = paymentCheckoutService.createCheckout(orderId, createPaymentRequest);

        assertThat(checkoutResponse.providerCheckoutId()).isEqualTo("cs_test_existing");
        assertThat(checkoutResponse.checkoutUrl()).isEqualTo("https://checkout.stripe.test/existing");
        verifyNoInteractions(stripeCheckoutService);
    }

    @Test
    void createCheckout_WhenStripeConnectionFails_ShouldPropagateWithoutAssociating() throws Exception {
        mockPreparedPayment(null, null);
        var connectionFailure = new ApiConnectionException("Connection timed out.");
        when(stripeCheckoutService.createCheckoutSession(any())).thenThrow(connectionFailure);

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isSameAs(connectionFailure);

        verify(checkoutStateService, never())
                .associateCheckout(any(), any(), any(), any(), any());
    }

    @Test
    void createCheckout_WhenAssociationFails_ShouldPropagateInsteadOfReturningUnpersistedUrl() throws Exception {
        mockPreparedPayment(null, null);
        var associationFailure = new DataAccessResourceFailureException("Storage unavailable.");
        when(stripeCheckoutService.createCheckoutSession(any()))
                .thenReturn(new StripeCheckoutResponse("cs_test_local", "https://checkout.stripe.test/local"));
        when(checkoutStateService.associateCheckout(orderId, paymentId, PaymentProvider.STRIPE,
                "cs_test_local", "https://checkout.stripe.test/local")).thenThrow(associationFailure);

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                .isSameAs(associationFailure);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "PAYPAL", "NONE" })
    void createCheckout_WhenProviderIsUnsupported_ShouldRejectBeforeCreatingLocalAttempt(PaymentProvider provider) {
        var unsupportedPaymentRequest = new CreatePaymentAttemptRequest(provider, UUID.randomUUID().toString());

        assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, unsupportedPaymentRequest))
                .isInstanceOf(InvalidPaymentStateException.class);

        verifyNoInteractions(paymentCreationService, checkoutStateService, stripeCheckoutService);
    }

    @Test
    void createCheckout_WhenCallerOwnsTransaction_ShouldRejectBeforeAnyEffects() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> paymentCheckoutService.createCheckout(orderId, createPaymentRequest))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Checkout coordination must run outside a database transaction.");
            verifyNoInteractions(paymentCreationService, checkoutStateService, stripeCheckoutService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    private void mockPreparedPayment(String checkoutId, String checkoutUrl) {
        when(paymentCreationService.createPaymentAttempt(orderId, createPaymentRequest))
                .thenReturn(PaymentAttemptResponse.builder().id(paymentId).orderId(orderId).build());
        when(checkoutStateService.prepareCheckout(orderId, paymentId, PaymentProvider.STRIPE))
                .thenReturn(new PaymentCheckoutData(paymentId, PaymentProvider.STRIPE, new BigDecimal("247.00"),
                        Currency.USD, checkoutId, checkoutUrl));
    }
}
