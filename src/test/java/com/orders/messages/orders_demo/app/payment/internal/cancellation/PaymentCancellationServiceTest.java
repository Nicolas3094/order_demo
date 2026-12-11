package com.orders.messages.orders_demo.app.payment.internal.cancellation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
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
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentAttemptResponse;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentNotFoundException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.PaymentProviderException;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.CancelProviderRequest;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class PaymentCancellationServiceTest {
    private static final String CHECKOUT_ID = "checkout-reference";
    private static final String CHECKOUT_URL = "https://provider.example/checkout";

    @Mock
    private PaymentAttemptRepository paymentAttemptRepository;
    @Mock
    private PaymentAttemptTransitionService paymentAttemptTransitionService;
    @Mock
    private CancelProviderGatewayResolver cancelProviderGatewayResolver;
    @Mock
    private CancelProviderGateway cancelProviderGateway;
    @InjectMocks
    private PaymentCancellationService paymentCancellationService;

    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = { "CREATED", "PROCESSING" })
    void cancelPayment_WhenPaymentIsOpen_ShouldConfirmProviderCancellationBeforeLocalTransition(
            PaymentStatus paymentStatus) {
        var persistedPayment = createPaymentAttempt(paymentStatus, PaymentProvider.STRIPE);
        var cancelledPaymentResponse = createCancelledPaymentResponse();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(cancelProviderGatewayResolver.resolve(PaymentProvider.STRIPE)).thenReturn(cancelProviderGateway);
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId)).thenReturn(cancelledPaymentResponse);

        var paymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(paymentResponse).isSameAs(cancelledPaymentResponse);
        var cancellationOperations = inOrder(cancelProviderGatewayResolver, cancelProviderGateway,
                paymentAttemptTransitionService);
        cancellationOperations.verify(cancelProviderGatewayResolver).resolve(PaymentProvider.STRIPE);
        cancellationOperations.verify(cancelProviderGateway)
                .cancelRequest(new CancelProviderRequest(paymentId, CHECKOUT_ID));
        cancellationOperations.verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
        assertThat(persistedPayment.getStatus()).isEqualTo(paymentStatus);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentProvider.class, names = { "STRIPE", "PAYPAL" })
    void cancelPayment_WhenProviderDiffers_ShouldSelectItsGateway(PaymentProvider paymentProvider) {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, paymentProvider);
        var cancelledPaymentResponse = createCancelledPaymentResponse();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(cancelProviderGatewayResolver.resolve(paymentProvider)).thenReturn(cancelProviderGateway);
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId)).thenReturn(cancelledPaymentResponse);

        var paymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(paymentResponse).isSameAs(cancelledPaymentResponse);
        verify(cancelProviderGatewayResolver).resolve(paymentProvider);
        verify(cancelProviderGateway).cancelRequest(new CancelProviderRequest(paymentId, CHECKOUT_ID));
    }

    @Test
    void cancelPayment_WhenAlreadyCancelled_ShouldReturnStoredPaymentWithoutGatewayOrTransition() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.CANCELLED, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        var paymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(paymentResponse.id()).isEqualTo(paymentId);
        assertThat(paymentResponse.status()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(paymentResponse.amount()).isEqualByComparingTo("246.00");
        verifyNoInteractions(cancelProviderGatewayResolver, cancelProviderGateway, paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenPaymentIsMissing_ShouldRejectWithoutEffects() {
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.empty());

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(cancelProviderGatewayResolver, cancelProviderGateway, paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenPaymentBelongsToAnotherOrder_ShouldRejectWithoutEffects() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        UUID anotherOrderId = UUID.randomUUID();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(anotherOrderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(PaymentNotFoundException.class);
        verifyNoInteractions(cancelProviderGatewayResolver, cancelProviderGateway, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, names = { "SUCCEEDED", "FAILED" })
    void cancelPayment_WhenPaymentIsClosed_ShouldRejectBeforeResolvingGateway(PaymentStatus paymentStatus) {
        var persistedPayment = createPaymentAttempt(paymentStatus, PaymentProvider.STRIPE);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Closed payments cannot be cancelled.");
        verifyNoInteractions(cancelProviderGatewayResolver, cancelProviderGateway, paymentAttemptTransitionService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t" })
    void cancelPayment_WhenCheckoutReferenceIsMissing_ShouldRejectBeforeResolvingGateway(String checkoutId) {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        ReflectionTestUtils.setField(persistedPayment, "providerCheckoutId", checkoutId);
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Payment cancellation requires confirmation of the provider checkout.");
        verifyNoInteractions(cancelProviderGatewayResolver, cancelProviderGateway, paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenProviderIsUnsupported_ShouldPropagateWithoutLocalTransition() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.PAYPAL);
        var unsupportedProviderFailure = new InvalidPaymentStateException("Cancel provider is not supported: PAYPAL");
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(cancelProviderGatewayResolver.resolve(PaymentProvider.PAYPAL)).thenThrow(unsupportedProviderFailure);

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isSameAs(unsupportedProviderFailure);
        verifyNoInteractions(cancelProviderGateway, paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenProviderFails_ShouldPropagateWithoutLocalTransition() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        var providerFailure = new PaymentProviderException("Cannot cancel provider payment.");
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(cancelProviderGatewayResolver.resolve(PaymentProvider.STRIPE)).thenReturn(cancelProviderGateway);
        doThrow(providerFailure).when(cancelProviderGateway)
                .cancelRequest(new CancelProviderRequest(paymentId, CHECKOUT_ID));

        Throwable cancellationFailure = catchThrowable(
                () -> paymentCancellationService.cancelPayment(orderId, paymentId));

        assertThat(cancellationFailure).isSameAs(providerFailure);
        assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
        verifyNoInteractions(paymentAttemptTransitionService);
    }

    @Test
    void cancelPayment_WhenLocalTransitionFails_ShouldPropagateAndAllowRetry() {
        var persistedPayment = createPaymentAttempt(PaymentStatus.PROCESSING, PaymentProvider.STRIPE);
        var localFailure = new DataAccessResourceFailureException("Database unavailable.");
        var cancelledPaymentResponse = createCancelledPaymentResponse();
        when(paymentAttemptRepository.findById(paymentId)).thenReturn(Optional.of(persistedPayment));
        when(cancelProviderGatewayResolver.resolve(PaymentProvider.STRIPE)).thenReturn(cancelProviderGateway);
        when(paymentAttemptTransitionService.markAsCancelled(orderId, paymentId))
                .thenThrow(localFailure).thenReturn(cancelledPaymentResponse);

        Throwable firstFailure = catchThrowable(() -> paymentCancellationService.cancelPayment(orderId, paymentId));
        var retriedPaymentResponse = paymentCancellationService.cancelPayment(orderId, paymentId);

        assertThat(firstFailure).isSameAs(localFailure);
        assertThat(retriedPaymentResponse).isSameAs(cancelledPaymentResponse);
        var cancellationOperations = inOrder(cancelProviderGateway, paymentAttemptTransitionService);
        cancellationOperations.verify(cancelProviderGateway)
                .cancelRequest(new CancelProviderRequest(paymentId, CHECKOUT_ID));
        cancellationOperations.verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
        cancellationOperations.verify(cancelProviderGateway)
                .cancelRequest(new CancelProviderRequest(paymentId, CHECKOUT_ID));
        cancellationOperations.verify(paymentAttemptTransitionService).markAsCancelled(orderId, paymentId);
    }

    @Test
    void cancelPayment_WhenCallerTransactionIsActive_ShouldRejectBeforeReadingPayment() {
        boolean originalTransactionState = TransactionSynchronizationManager.isActualTransactionActive();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        try {
            Throwable cancellationFailure = catchThrowable(
                    () -> paymentCancellationService.cancelPayment(orderId, paymentId));

            assertThat(cancellationFailure).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Payment cancellation must run outside a database transaction.");
            verifyNoInteractions(paymentAttemptRepository, cancelProviderGatewayResolver, cancelProviderGateway,
                    paymentAttemptTransitionService);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(originalTransactionState);
        }
    }

    private PaymentAttemptEntity createPaymentAttempt(PaymentStatus status, PaymentProvider provider) {
        return PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(provider)
                .status(status)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .idempotencyKey("cancellation-key")
                .providerCheckoutId(CHECKOUT_ID)
                .checkoutUrl(CHECKOUT_URL)
                .build();
    }

    private PaymentAttemptResponse createCancelledPaymentResponse() {
        return PaymentAttemptResponse.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(PaymentProvider.STRIPE)
                .status(PaymentStatus.CANCELLED)
                .amount(new BigDecimal("246.00"))
                .idempotencyKey("cancellation-key")
                .build();
    }
}
