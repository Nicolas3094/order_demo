package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutRequest;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutResponse;
import com.orders.messages.orders_demo.app.payment.internal.provider.stripe.StripeCheckoutService;
import com.stripe.exception.ApiConnectionException;

@ExtendWith(MockitoExtension.class)
class PaymentCheckoutRecoveryServiceTest {
    private static final String CHECKOUT_ID = "cs_recovered";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/recovered";
    @Mock
    private PaymentCheckoutStateService checkoutStateService;
    @Mock
    private StripeCheckoutService stripeCheckoutService;
    @InjectMocks
    private PaymentCheckoutRecoveryService checkoutRecoveryService;

    private UUID orderId;
    private UUID paymentId;
    private StripeCheckoutRequest savedRequest;
    private PaymentCheckoutData checkoutData;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
        savedRequest = new StripeCheckoutRequest(paymentId,
                new BigDecimal("246.00"),
                Currency.MXN,
                "https://original.example/success",
                "https://original.example/cancel");
        checkoutData = new PaymentCheckoutData(paymentId,
                PaymentProvider.STRIPE,
                savedRequest.amount(),
                savedRequest.currency(),
                null,
                null,
                savedRequest);
    }

    @Test
    void recoverCheckout_WhenOriginalRequestIsAvailable_ShouldReplayAndReturnCommittedAssociation() throws Exception {
        var recoveredSession = new StripeCheckoutResponse(CHECKOUT_ID, CHECKOUT_URL);
        var expectedCheckout = new PaymentCheckoutResponse(
                paymentId, PaymentProvider.STRIPE, CHECKOUT_ID, CHECKOUT_URL);
        when(checkoutStateService.findRecoverableCheckout(orderId, paymentId)).thenReturn(Optional.of(checkoutData));
        when(stripeCheckoutService.createCheckoutSession(savedRequest)).thenReturn(recoveredSession);
        when(checkoutStateService.associateCheckout(
                orderId, paymentId, PaymentProvider.STRIPE, CHECKOUT_ID, CHECKOUT_URL))
                .thenReturn(expectedCheckout);

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).containsSame(expectedCheckout);
        verify(stripeCheckoutService).createCheckoutSession(savedRequest);
        verify(checkoutStateService).associateCheckout(
                orderId, paymentId, PaymentProvider.STRIPE, CHECKOUT_ID, CHECKOUT_URL);
    }

    @Test
    void recoverCheckout_WhenRecoveryIsNotSafe_ShouldLeaveAttemptUnchangedWithoutCallingStripe() {
        when(checkoutStateService.findRecoverableCheckout(orderId, paymentId)).thenReturn(Optional.empty());

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).isEmpty();
        verifyNoInteractions(stripeCheckoutService);
        verify(checkoutStateService, never()).associateCheckout(any(), any(), any(), any(), any());
    }

    @Test
    void recoverCheckout_WhenCheckoutAlreadyExists_ShouldReturnItWithoutCallingStripe() {
        var existingCheckout = new PaymentCheckoutData(paymentId, PaymentProvider.STRIPE, savedRequest.amount(),
                savedRequest.currency(), CHECKOUT_ID, CHECKOUT_URL, null);
        when(checkoutStateService.findRecoverableCheckout(orderId, paymentId))
                .thenReturn(Optional.of(existingCheckout));

        var recoveredCheckout = checkoutRecoveryService.recoverCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).contains(new PaymentCheckoutResponse(
                paymentId, PaymentProvider.STRIPE, CHECKOUT_ID, CHECKOUT_URL));
        verifyNoInteractions(stripeCheckoutService);
        verify(checkoutStateService, never()).associateCheckout(any(), any(), any(), any(), any());
    }

    @Test
    void recoverCheckout_WhenStripeFails_ShouldPreserveCauseWithoutAssociatingCheckout() throws Exception {
        var connectionFailure = new ApiConnectionException("Stripe response was lost.");
        when(checkoutStateService.findRecoverableCheckout(orderId, paymentId)).thenReturn(Optional.of(checkoutData));
        when(stripeCheckoutService.createCheckoutSession(savedRequest)).thenThrow(connectionFailure);

        Throwable recoveryFailure = catchThrowable(() -> checkoutRecoveryService.recoverCheckout(orderId, paymentId));

        assertThat(recoveryFailure).isInstanceOf(PaymentProviderException.class)
                .hasMessage("Cannot recover Stripe checkout.").hasCause(connectionFailure);
        verify(checkoutStateService, never()).associateCheckout(any(), any(), any(), any(), any());
    }

    @Test
    void recoverCheckout_WhenAssociationFails_ShouldNotReturnUncommittedCheckout() throws Exception {
        var storageFailure = new DataAccessResourceFailureException("Storage unavailable.");
        when(checkoutStateService.findRecoverableCheckout(orderId, paymentId)).thenReturn(Optional.of(checkoutData));
        when(stripeCheckoutService.createCheckoutSession(savedRequest))
                .thenReturn(new StripeCheckoutResponse(CHECKOUT_ID, CHECKOUT_URL));
        when(checkoutStateService.associateCheckout(orderId, paymentId, PaymentProvider.STRIPE, CHECKOUT_ID,
                CHECKOUT_URL))
                .thenThrow(storageFailure);

        Throwable recoveryFailure = catchThrowable(() -> checkoutRecoveryService.recoverCheckout(orderId, paymentId));

        assertThat(recoveryFailure).isSameAs(storageFailure);
    }

    @Test
    void recoverCheckout_WhenPaymentDoesNotExist_ShouldPropagateFailureWithoutCallingStripe() {
        when(checkoutStateService.findRecoverableCheckout(orderId, paymentId))
                .thenThrow(new PaymentNotFoundException());

        Throwable recoveryFailure = catchThrowable(() -> checkoutRecoveryService.recoverCheckout(orderId, paymentId));

        assertThat(recoveryFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(stripeCheckoutService);
    }

    @Test
    void recoverCheckout_WhenCallerTransactionIsActive_ShouldRejectBeforeAnyEffects() {
        boolean previousTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable recoveryFailure = catchThrowable(
                    () -> checkoutRecoveryService.recoverCheckout(orderId, paymentId));

            assertThat(recoveryFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Checkout recovery must run outside a database transaction.");
            verifyNoInteractions(checkoutStateService, stripeCheckoutService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(previousTransactionState);
        }
    }
}
