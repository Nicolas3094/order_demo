package com.orders.messages.orders_demo.app.payment.internal.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.StripeHttpTestConfiguration;
import com.orders.messages.orders_demo.app.common.enums.Currency;
import com.orders.messages.orders_demo.app.customer.internal.CustomerEntity;
import com.orders.messages.orders_demo.app.customer.internal.CustomerRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemEntity;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.api.RefundStatus;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidWebhookPayloadException;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.stripe.model.Refund;

import jakarta.persistence.EntityManager;

@SpringBootTest
@Import(StripeHttpTestConfiguration.class)
@TestPropertySource(properties = {
        "payments.reconciliation.initial-delay=3600000",
        "payments.expiration.initial-delay=3600000"
})
class PaymentRefundTransitionServiceIntegrationTest extends PostgresContainer {
    private static final String PAYMENT_INTENT_ID = "pi_payload_validation";
    private static final String PROVIDER_REFUND_ID = "re_payload_validation";

    @Autowired
    private PaymentRefundTransitionService paymentRefundTransitionService;
    @Autowired
    private PaymentRefundRepository paymentRefundRepository;
    @Autowired
    private PaymentAttemptRepository paymentAttemptRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private EntityManager entityManager;

    private UUID customerId;
    private UUID orderId;
    private UUID paymentId;
    private UUID paymentRefundId;

    @BeforeEach
    void setUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            customerId = customerRepository.saveAndFlush(
                    new CustomerEntity(UUID.randomUUID() + "@example.com", "Refund payload customer")).getId();
            var order = OrderEntity.builder()
                    .customerId(customerId)
                    .currency(Currency.MXN)
                    .addItem(OrderItemEntity.builder()
                            .sku("REFUND-PAYLOAD")
                            .description("Refund payload item")
                            .quantity(2L)
                            .unitPrice(new BigDecimal("123.00"))
                            .build())
                    .build();
            order.paymentInProgress();
            order.markAsPaid();
            orderId = orderRepository.saveAndFlush(order).getId();
            var paymentAttempt = paymentAttemptRepository.saveAndFlush(
                    PaymentAttemptEntity.builder()
                            .orderId(orderId)
                            .provider(PaymentProvider.STRIPE)
                            .providerRef(PAYMENT_INTENT_ID)
                            .idempotencyKey(UUID.randomUUID().toString())
                            .amount(new BigDecimal("246.00"))
                            .currency(Currency.MXN)
                            .status(PaymentStatus.SUCCEEDED)
                            .build());
            paymentId = paymentAttempt.getId();
            var paymentRefund = PaymentRefundEntity.builder()
                    .paymentAttempt(paymentAttempt)
                    .idempotencyKey(UUID.randomUUID().toString())
                    .build();
            paymentRefund.markAsPending(PROVIDER_REFUND_ID);
            paymentRefundId = paymentRefundRepository.saveAndFlush(paymentRefund).getId();
        });
    }

    @AfterEach
    void cleanUp() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            paymentRefundRepository.deleteById(paymentRefundId);
            paymentRefundRepository.flush();
            paymentAttemptRepository.deleteById(paymentId);
            paymentAttemptRepository.flush();
            orderRepository.deleteById(orderId);
            orderRepository.flush();
            customerRepository.deleteById(customerId);
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void shouldRejectMissingOrBlankIdWithoutChangingPersistedRefund(String providerRefundId) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setId(providerRefundId);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund ID is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void shouldRejectMissingOrBlankPaymentIntentWithoutChangingPersistedRefund(String paymentIntentId) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setPaymentIntent(paymentIntentId);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund payment intent is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void shouldRejectMissingOrBlankCurrencyWithoutChangingPersistedRefund(String currency) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setCurrency(currency);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund currency is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void shouldRejectMissingOrBlankStatusWithoutChangingPersistedRefund(String status) {
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(status);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund status is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldRejectMissingAmountWithoutChangingPersistedRefund() {
        var stripeRefund = createStripeRefund();
        stripeRefund.setAmount(null);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class)
                .hasMessage("Webhook refund amount is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldApplyCompletePayloadAndKeepOriginalPaymentAndOrderUnchanged() {
        var stripeRefund = createStripeRefund();

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        var persistedRefund = readRefund();
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertOriginalPaymentAndOrderUnchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action", "succeeded" })
    void shouldKeepSucceededRefundUnchangedForDelayedOrRepeatedNotifications(String receivedStatus) {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(receivedStatus);

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        assertSucceededRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldPersistConfirmedBankFailureAfterRefundSucceeded() {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus("failed");
        stripeRefund.setFailureReason("declined");

        paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId);

        var persistedRefund = readRefund();
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(persistedRefund.getFailureReason()).isEqualTo("declined");
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getVersion()).isGreaterThan(refundBeforeNotification.getVersion());
        assertOriginalPaymentAndOrderUnchanged();
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void shouldRejectDelayedNotificationForAnotherRefundBeforeIgnoringItsStatus(String delayedStatus) {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(delayedStatus);
        stripeRefund.setId("re_another_refund");

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund reference does not match with registered one.");
        assertSucceededRefundUnchanged(refundBeforeNotification);
    }

    @ParameterizedTest
    @ValueSource(strings = { "pending", "requires_action" })
    void shouldRejectDelayedNotificationWithDifferentAmountBeforeIgnoringItsStatus(String delayedStatus) {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var stripeRefund = createStripeRefund();
        stripeRefund.setStatus(delayedStatus);
        stripeRefund.setAmount(1L);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(stripeRefund, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund attempt does not match with registered amount and/or currency.");
        assertSucceededRefundUnchanged(refundBeforeNotification);
    }

    private void markRefundAsSucceeded() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedRefund = paymentRefundRepository.findById(paymentRefundId).orElseThrow();
            persistedRefund.markAsSucceeded(PROVIDER_REFUND_ID);
        });
    }

    private void assertSucceededRefundUnchanged(PaymentRefundEntity refundBeforeNotification) {
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertThat(persistedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(persistedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(persistedRefund.getCreatedAt()).isEqualTo(refundBeforeNotification.getCreatedAt());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeNotification.getUpdatedAt());
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeNotification.getVersion());
        assertOriginalPaymentAndOrderUnchanged();
    }

    private PaymentRefundEntity readRefund() {
        return transactionTemplate.execute(transactionStatus -> {
            entityManager.clear();
            return paymentRefundRepository.findById(paymentRefundId).orElseThrow();
        });
    }

    private void assertPersistedRefundUnchanged(PaymentRefundEntity refundBeforeNotification) {
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertThat(persistedRefund.getAmount()).isEqualByComparingTo("246.00");
        assertThat(persistedRefund.getCurrency()).isEqualTo(Currency.MXN);
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeNotification.getVersion());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeNotification.getUpdatedAt());
        assertOriginalPaymentAndOrderUnchanged();
    }

    private void assertOriginalPaymentAndOrderUnchanged() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        });
    }

    private Refund createStripeRefund() {
        var stripeRefund = new Refund();
        stripeRefund.setId(PROVIDER_REFUND_ID);
        stripeRefund.setPaymentIntent(PAYMENT_INTENT_ID);
        stripeRefund.setAmount(24600L);
        stripeRefund.setCurrency("mxn");
        stripeRefund.setStatus("succeeded");
        return stripeRefund;
    }
}
