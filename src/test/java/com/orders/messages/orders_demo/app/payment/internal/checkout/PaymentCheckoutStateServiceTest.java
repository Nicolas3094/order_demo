package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderGateway;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderGatewayResolver;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderPolicy;
import com.orders.messages.orders_demo.app.payment.internal.provider.CheckoutProviderRequest;
import com.orders.messages.orders_demo.app.payment.internal.transition.PaymentAttemptTransitionService;

@ExtendWith(MockitoExtension.class)
class PaymentCheckoutStateServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    @Mock
    private PaymentAttemptRepository paymentRepository;
    @Mock
    private PaymentAttemptTransitionService paymentTransitionService;
    @Mock
    private PaymentCheckoutRequestRepository checkoutRequestRepository;
    @Mock
    private CheckoutProviderGatewayResolver checkoutGatewayResolver;
    @Mock
    private CheckoutProviderGateway checkoutGateway;
    private PaymentCheckoutStateService checkoutStateService;
    private UUID orderId;
    private UUID paymentId;

    @BeforeEach
    void setUp() {
        orderId = UUID.randomUUID();
        paymentId = UUID.randomUUID();
        checkoutStateService = new PaymentCheckoutStateService(paymentRepository, paymentTransitionService,
                checkoutRequestRepository, checkoutGatewayResolver, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void prepareCheckout_WhenProviderIsNotStripe_ShouldStoreItsPolicyWithoutCallingExternalCheckout() {
        var payment = createPayment(PaymentStatus.CREATED);
        var policy = createPolicy();
        var originalRequest = policy.prepareRequest(paymentId, payment.getAmount(), payment.getCurrency());
        var storedRequest = createStoredRequest(payment, originalRequest, policy, NOW);
        when(paymentRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(payment));
        when(checkoutGatewayResolver.resolve(PaymentProvider.PAYPAL)).thenReturn(checkoutGateway);
        when(checkoutGateway.policy()).thenReturn(policy);
        when(checkoutRequestRepository.findById(paymentId)).thenReturn(Optional.of(storedRequest));

        var checkoutData = checkoutStateService.prepareCheckout(orderId, paymentId, PaymentProvider.PAYPAL);

        var requestCaptor = ArgumentCaptor.forClass(PaymentCheckoutRequestEntity.class);
        verify(checkoutRequestRepository).save(requestCaptor.capture());
        assertThat(requestCaptor.getValue().usesCurrentRequestFormat(policy)).isTrue();
        assertThat(requestCaptor.getValue().toProviderRequest().successUrl()).isEqualTo(policy.successUrl());
        assertThat(checkoutData.provider()).isEqualTo(PaymentProvider.PAYPAL);
        assertThat(checkoutData.checkoutRequest()).isEqualTo(originalRequest);
        verify(paymentTransitionService).startProcessing(orderId, paymentId);
        verify(checkoutGateway, never()).createCheckout(any());
    }

    @ParameterizedTest
    @CsvSource({ "0,true", "7199,true", "7200,false", "82800,false", "-1,false" })
    void findRecoverableCheckout_WhenProviderWindowDiffers_ShouldUseItsOwnWindow(long ageInSeconds, boolean recoverable) {
        var payment = createPayment(PaymentStatus.PROCESSING);
        var policy = createPolicy();
        var storedRequest = createStoredRequest(payment, policy.prepareRequest(paymentId, payment.getAmount(), payment.getCurrency()),
                policy, NOW.minusSeconds(ageInSeconds));
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(checkoutGatewayResolver.find(PaymentProvider.PAYPAL)).thenReturn(Optional.of(checkoutGateway));
        when(checkoutGateway.policy()).thenReturn(policy);
        when(checkoutRequestRepository.findById(paymentId)).thenReturn(Optional.of(storedRequest));

        var recoveredCheckout = checkoutStateService.findRecoverableCheckout(orderId, paymentId);

        assertThat(recoveredCheckout.isPresent()).isEqualTo(recoverable);
        verifyNoInteractions(paymentTransitionService);
    }

    @ParameterizedTest
    @ValueSource(strings = { "apiVersion", "requestVersion" })
    void findRecoverableCheckout_WhenRequestVersionChanges_ShouldLeaveRequestUnchanged(String changedField) {
        var payment = createPayment(PaymentStatus.PROCESSING);
        var policy = createPolicy();
        var storedRequest = createStoredRequest(payment, policy.prepareRequest(paymentId, payment.getAmount(), payment.getCurrency()), policy, NOW);
        ReflectionTestUtils.setField(storedRequest, changedField, incompatibleVersionValue(changedField));
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(checkoutGatewayResolver.find(PaymentProvider.PAYPAL)).thenReturn(Optional.of(checkoutGateway));
        when(checkoutGateway.policy()).thenReturn(policy);
        when(checkoutRequestRepository.findById(paymentId)).thenReturn(Optional.of(storedRequest));

        var recoveredCheckout = checkoutStateService.findRecoverableCheckout(orderId, paymentId);

        assertThat(recoveredCheckout).isEmpty();
        verifyNoInteractions(paymentTransitionService);
    }

    @Test
    void findRecoverableCheckout_WhenCurrentReturnUrlsAreMissing_ShouldStillReturnOriginalUrls() {
        var payment = createPayment(PaymentStatus.PROCESSING);
        var originalPolicy = createPolicy();
        var originalRequest = originalPolicy.prepareRequest(paymentId, payment.getAmount(), payment.getCurrency());
        var storedRequest = createStoredRequest(payment, originalRequest, originalPolicy, NOW.minusSeconds(60));
        var currentPolicy = new CheckoutProviderPolicy(null, null, originalPolicy.apiVersion(),
                originalPolicy.requestVersion(), originalPolicy.recoveryWindow());
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(checkoutGatewayResolver.find(PaymentProvider.PAYPAL)).thenReturn(Optional.of(checkoutGateway));
        when(checkoutGateway.policy()).thenReturn(currentPolicy);
        when(checkoutRequestRepository.findById(paymentId)).thenReturn(Optional.of(storedRequest));

        var recoveredCheckout = checkoutStateService.findRecoverableCheckout(orderId, paymentId);

        assertThat(recoveredCheckout.orElseThrow().checkoutRequest()).isEqualTo(originalRequest);
    }

    @Test
    void prepareCheckout_WhenNewRequestHasNoReturnUrls_ShouldRejectBeforeStartingProcessing() {
        var payment = createPayment(PaymentStatus.CREATED);
        var policy = new CheckoutProviderPolicy(null, null, "provider-api-v2", 7, Duration.ofHours(2));
        when(paymentRepository.findByIdForUpdate(paymentId)).thenReturn(Optional.of(payment));
        when(checkoutGatewayResolver.resolve(PaymentProvider.PAYPAL)).thenReturn(checkoutGateway);
        when(checkoutGateway.policy()).thenReturn(policy);

        Throwable preparationFailure = catchThrowable(() -> checkoutStateService.prepareCheckout(orderId, paymentId, PaymentProvider.PAYPAL));

        assertThat(preparationFailure).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(paymentTransitionService);
        verify(checkoutRequestRepository, never()).save(any());
    }

    private Object incompatibleVersionValue(String fieldName) {
        return Map.of("apiVersion", "legacy-api", "requestVersion", 0).get(fieldName);
    }

    private CheckoutProviderPolicy createPolicy() {
        return new CheckoutProviderPolicy("https://provider.example/success", "https://provider.example/cancel",
                "provider-api-v2", 7, Duration.ofHours(2));
    }

    private PaymentAttemptEntity createPayment(PaymentStatus status) {
        return PaymentAttemptEntity.builder()
                .id(paymentId)
                .orderId(orderId)
                .provider(PaymentProvider.PAYPAL)
                .status(status)
                .amount(new BigDecimal("246.00"))
                .currency(Currency.MXN)
                .build();
    }

    private PaymentCheckoutRequestEntity createStoredRequest(PaymentAttemptEntity payment, CheckoutProviderRequest request,
            CheckoutProviderPolicy policy, Instant preparedAt) {
        var storedRequest = new PaymentCheckoutRequestEntity(payment, request, preparedAt, policy);
        ReflectionTestUtils.setField(storedRequest, "paymentId", paymentId);
        return storedRequest;
    }
}
