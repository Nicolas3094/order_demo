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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.order.OrderInternalApiImpl;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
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
import com.orders.messages.orders_demo.app.payment.internal.provider.RefundProviderResult;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ PaymentRefundTransitionService.class, OrderInternalApiImpl.class })
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentRefundTransitionServiceIntegrationTest extends PostgresContainer {
    private static final String PAYMENT_REFERENCE = "original-payment";
    private static final String PROVIDER_REFUND_ID = "provider-refund";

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
                            .provider(PaymentProvider.PAYPAL)
                            .providerRef(PAYMENT_REFERENCE)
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
    void shouldRejectMissingOrBlankProviderReferenceWithoutChangingPersistedRefund(String providerRefundId) {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, providerRefundId, PAYMENT_REFERENCE, new BigDecimal("246.00"), Currency.MXN, null);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class).hasMessage("Refund provider reference is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { " ", "\t\n" })
    void shouldRejectMissingOrBlankPaymentReferenceWithoutChangingPersistedRefund(String paymentReference) {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, PROVIDER_REFUND_ID, paymentReference, new BigDecimal("246.00"), Currency.MXN, null);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class).hasMessage("Refund payment reference is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldRejectMissingCurrencyWithoutChangingPersistedRefund() {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, PROVIDER_REFUND_ID, PAYMENT_REFERENCE, new BigDecimal("246.00"), null, null);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class).hasMessage("Refund currency is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldRejectMissingStatusWithoutChangingPersistedRefund() {
        var refundResult = new RefundProviderResult(
                null, PROVIDER_REFUND_ID, PAYMENT_REFERENCE, new BigDecimal("246.00"), Currency.MXN, null);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class).hasMessage("Refund status is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldRejectMissingAmountWithoutChangingPersistedRefund() {
        var refundResult = new RefundProviderResult(
                RefundStatus.SUCCEEDED, PROVIDER_REFUND_ID, PAYMENT_REFERENCE, null, Currency.MXN, null);
        var refundBeforeNotification = readRefund();

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidWebhookPayloadException.class).hasMessage("Refund amount is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldConfirmRefundAndMarkOrderRefundedWithoutChangingOriginalPayment() {
        var refundResult = new RefundProviderResult(RefundStatus.SUCCEEDED, PROVIDER_REFUND_ID, PAYMENT_REFERENCE,
                new BigDecimal("246.0000"), Currency.MXN, null);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        var persistedRefund = readRefund();
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(persistedRefund.getStatus());
        assertThat(paymentRefundResponse.amount()).isEqualByComparingTo(persistedRefund.getAmount());
        assertThat(paymentRefundResponse.currency()).isEqualTo(persistedRefund.getCurrency());
        assertThat(persistedRefund.getProvider()).isEqualTo(PaymentProvider.PAYPAL);
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getFailureReason()).isNull();
        assertOriginalPaymentAndOrderState(OrderStatus.REFUNDED);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION", "SUCCEEDED" })
    void shouldKeepSucceededRefundUnchangedForDelayedOrRepeatedResults(RefundStatus receivedStatus) {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var refundResult = createRefundResult(receivedStatus);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(paymentRefundResponse.amount()).isEqualByComparingTo(refundBeforeNotification.getAmount());
        assertThat(paymentRefundResponse.updatedAt()).isEqualTo(refundBeforeNotification.getUpdatedAt());
        assertSucceededRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldReturnOrderToPaidWhenSucceededRefundLaterFails() {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var refundResult = createRefundResult(RefundStatus.FAILED);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        var persistedRefund = readRefund();
        assertThat(paymentRefundResponse.id()).isEqualTo(paymentRefundId);
        assertThat(paymentRefundResponse.status()).isEqualTo(persistedRefund.getStatus());
        assertThat(paymentRefundResponse.amount()).isEqualByComparingTo(persistedRefund.getAmount());
        assertThat(paymentRefundResponse.currency()).isEqualTo(persistedRefund.getCurrency());
        assertThat(persistedRefund.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(persistedRefund.getFailureReason()).isEqualTo("declined");
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(PROVIDER_REFUND_ID);
        assertThat(persistedRefund.getVersion()).isGreaterThan(refundBeforeNotification.getVersion());
        assertOriginalPaymentAndOrderUnchanged();
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void shouldRejectDelayedResultForAnotherRefundBeforeIgnoringStatus(RefundStatus receivedStatus) {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var refundResult = new RefundProviderResult(receivedStatus, "another-refund", PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, null);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund reference does not match the registered reference.");
        assertSucceededRefundUnchanged(refundBeforeNotification);
    }

    @ParameterizedTest
    @EnumSource(value = RefundStatus.class, names = { "PENDING", "REQUIRES_ACTION" })
    void shouldRejectDelayedResultWithDifferentAmountBeforeIgnoringStatus(RefundStatus receivedStatus) {
        markRefundAsSucceeded();
        var refundBeforeNotification = readRefund();
        var refundResult = new RefundProviderResult(receivedStatus, PROVIDER_REFUND_ID, PAYMENT_REFERENCE,
                new BigDecimal("0.01"), Currency.MXN, null);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidPaymentStateException.class)
                .hasMessage("Refund amount or currency does not match the registered refund.");
        assertSucceededRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldRollBackWhenFailureDetailsAreMissing() {
        var refundBeforeNotification = readRefund();
        var refundResult = new RefundProviderResult(RefundStatus.FAILED, PROVIDER_REFUND_ID, PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, null);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(NullPointerException.class)
                .hasMessage("Refund failure reason is required.");
        assertPersistedRefundUnchanged(refundBeforeNotification);
    }

    @Test
    void shouldAcceptTwoSuccessNotificationsWithoutChangingRefundOrOrderTwice() {
        var refundResult = createRefundResult(RefundStatus.SUCCEEDED);
        paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);
        var refundBeforeRepeat = readRefund();
        var orderBeforeRepeat = readOrder();

        Throwable repeatedNotificationFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(repeatedNotificationFailure).isNull();
        assertSucceededRefundUnchanged(refundBeforeRepeat);
        var persistedOrder = readOrder();
        assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(persistedOrder.getVersion()).isEqualTo(orderBeforeRepeat.getVersion());
        assertThat(persistedOrder.getUpdatedAt()).isEqualTo(orderBeforeRepeat.getUpdatedAt());
    }

    @Test
    void shouldRollBackRefundWhenOrderCannotBeMarkedRefunded() {
        transactionTemplate.executeWithoutResult(status -> {
            entityManager.createQuery("update OrderEntity orderEntity set orderEntity.status = :status where orderEntity.id = :orderId")
                    .setParameter("status", OrderStatus.CANCELLED)
                    .setParameter("orderId", orderId)
                    .executeUpdate();
            entityManager.clear();
        });
        var refundBeforeNotification = readRefund();
        var orderBeforeNotification = readOrder();
        var refundResult = createRefundResult(RefundStatus.SUCCEEDED);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(InvalidOrderStateException.class);
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getStatus()).isEqualTo(refundBeforeNotification.getStatus());
        assertThat(persistedRefund.getProviderRefundId()).isEqualTo(refundBeforeNotification.getProviderRefundId());
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeNotification.getVersion());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeNotification.getUpdatedAt());
        assertThat(readOrder().getVersion()).isEqualTo(orderBeforeNotification.getVersion());
        assertOriginalPaymentAndOrderState(OrderStatus.CANCELLED);
    }

    private OrderEntity readOrder() {
        return transactionTemplate.execute(status -> {
            entityManager.clear();
            return orderRepository.findById(orderId).orElseThrow();
        });
    }

    @Test
    void shouldKeepPaidOrderUnchangedWhenPendingRefundFails() {
        var orderBeforeFailure = readOrder();
        var refundResult = createRefundResult(RefundStatus.FAILED);

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.FAILED);
        assertThat(readRefund().getFailureReason()).isEqualTo("declined");
        var persistedOrder = readOrder();
        assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(persistedOrder.getVersion()).isEqualTo(orderBeforeFailure.getVersion());
        assertThat(persistedOrder.getUpdatedAt()).isEqualTo(orderBeforeFailure.getUpdatedAt());
    }

    @Test
    void shouldRestoreOrderOnceWhenFailureAfterSuccessIsRepeated() {
        markRefundAsSucceeded();
        var refundResult = createRefundResult(RefundStatus.FAILED);
        paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);
        var refundBeforeRepeat = readRefund();
        var orderBeforeRepeat = readOrder();

        var paymentRefundResponse = paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId);

        assertThat(paymentRefundResponse.status()).isEqualTo(RefundStatus.FAILED);
        var persistedRefund = readRefund();
        assertThat(persistedRefund.getVersion()).isEqualTo(refundBeforeRepeat.getVersion());
        assertThat(persistedRefund.getUpdatedAt()).isEqualTo(refundBeforeRepeat.getUpdatedAt());
        var persistedOrder = readOrder();
        assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(persistedOrder.getVersion()).isEqualTo(orderBeforeRepeat.getVersion());
        assertThat(persistedOrder.getUpdatedAt()).isEqualTo(orderBeforeRepeat.getUpdatedAt());
    }

    @Test
    void shouldRollBackOrderRestorationWhenFailedRefundHasInvalidFailureDetails() {
        markRefundAsSucceeded();
        var refundBeforeFailure = readRefund();
        var orderBeforeFailure = readOrder();
        var refundResult = new RefundProviderResult(RefundStatus.FAILED, PROVIDER_REFUND_ID, PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, null);

        Throwable transitionFailure = catchThrowable(
                () -> paymentRefundTransitionService.transitionRefundState(refundResult, paymentRefundId));

        assertThat(transitionFailure).isInstanceOf(NullPointerException.class)
                .hasMessage("Refund failure reason is required.");
        assertSucceededRefundUnchanged(refundBeforeFailure);
        var persistedOrder = readOrder();
        assertThat(persistedOrder.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(persistedOrder.getVersion()).isEqualTo(orderBeforeFailure.getVersion());
        assertThat(persistedOrder.getUpdatedAt()).isEqualTo(orderBeforeFailure.getUpdatedAt());
    }

    private void markRefundAsSucceeded() {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            var persistedRefund = paymentRefundRepository.findById(paymentRefundId).orElseThrow();
            persistedRefund.markAsSucceeded(PROVIDER_REFUND_ID);
            var persistedOrder = orderRepository.findById(orderId).orElseThrow();
            persistedOrder.refund();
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
        assertOriginalPaymentAndOrderState(OrderStatus.REFUNDED);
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
        assertOriginalPaymentAndOrderState(OrderStatus.PAID);
    }

    private void assertOriginalPaymentAndOrderState(OrderStatus expectedOrderStatus) {
        transactionTemplate.executeWithoutResult(transactionStatus -> {
            entityManager.clear();
            assertThat(paymentAttemptRepository.findById(paymentId).orElseThrow().getStatus())
                    .isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(expectedOrderStatus);
        });
    }

    private RefundProviderResult createRefundResult(RefundStatus status) {
        return new RefundProviderResult(status, PROVIDER_REFUND_ID, PAYMENT_REFERENCE,
                new BigDecimal("246.00"), Currency.MXN, "declined");
    }
}
