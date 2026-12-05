package com.orders.messages.orders_demo.app.repositories;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.PostgresContainer;
import com.orders.messages.orders_demo.app.payment.api.PaymentProvider;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptRepository;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;

@Transactional
@SpringBootTest
class PaymentCheckoutRepositoryIntegrationTest extends PostgresContainer {
    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PaymentAttemptRepository paymentRepository;

    @Test
    void shouldPersistCheckoutPairAndUrlLongerThanDefaultVarcharWithoutChangingProviderReference() {
        String checkoutUrl = "https://checkout.stripe.test/" + "x".repeat(1000);
        var paymentAttempt = createPayment(PaymentProvider.STRIPE, "cs_test_local", checkoutUrl);
        var savedPayment = paymentRepository.saveAndFlush(paymentAttempt);
        entityManager.clear();

        var persistedPayment = paymentRepository.findById(savedPayment.getId()).orElseThrow();

        assertThat(persistedPayment.getProviderCheckoutId()).isEqualTo("cs_test_local");
        assertThat(persistedPayment.getCheckoutUrl()).isEqualTo(checkoutUrl);
        assertThat(persistedPayment.getProviderRef()).isNull();
        assertThat(persistedPayment.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void shouldRejectSameCheckoutIdOnDifferentPaymentsForSameProvider() {
        paymentRepository.saveAndFlush(
                createPayment(PaymentProvider.STRIPE, "shared-checkout", "https://checkout.stripe.test/first"));
        var duplicateCheckoutPayment = createPayment(PaymentProvider.STRIPE, "shared-checkout",
                "https://checkout.stripe.test/second");

        assertThatThrownBy(() -> paymentRepository.saveAndFlush(duplicateCheckoutPayment))
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("uk_provider_checkout_id");
    }

    @Test
    void shouldAllowSameCheckoutIdForDifferentProviders() {
        var stripePayment = paymentRepository.saveAndFlush(
                createPayment(PaymentProvider.STRIPE, "shared-checkout", "https://checkout.stripe.test/local"));
        var paypalPayment = paymentRepository.saveAndFlush(
                createPayment(PaymentProvider.PAYPAL, "shared-checkout", "https://checkout.paypal.test/local"));
        entityManager.clear();

        var persistedPayments = paymentRepository.findAllById(List.of(stripePayment.getId(), paypalPayment.getId()));

        assertThat(persistedPayments).hasSize(2);
        assertThat(persistedPayments).extracting(PaymentAttemptEntity::getProvider)
                .containsExactlyInAnyOrder(PaymentProvider.STRIPE, PaymentProvider.PAYPAL);
    }

    @Test
    void shouldRejectCheckoutIdWithoutUrlAtDatabaseLevel() {
        var savedPayment = paymentRepository.saveAndFlush(
                createPayment(PaymentProvider.STRIPE, "cs_test_local", "https://checkout.stripe.test/local"));
        entityManager.clear();

        assertThatThrownBy(() -> entityManager
                .createNativeQuery("UPDATE payment_attempt SET checkout_url = NULL WHERE id = :paymentId")
                .setParameter("paymentId", savedPayment.getId()).executeUpdate())
                .isInstanceOf(PersistenceException.class).hasStackTraceContaining("ck_payment_checkout_pair");
    }

    @Test
    void shouldRejectCheckoutUrlWithoutIdAtDatabaseLevel() {
        var savedPayment = paymentRepository.saveAndFlush(
                createPayment(PaymentProvider.STRIPE, "cs_test_local", "https://checkout.stripe.test/local"));
        entityManager.clear();

        assertThatThrownBy(() -> entityManager
                .createNativeQuery("UPDATE payment_attempt SET provider_checkout_id = NULL WHERE id = :paymentId")
                .setParameter("paymentId", savedPayment.getId()).executeUpdate())
                .isInstanceOf(PersistenceException.class).hasStackTraceContaining("ck_payment_checkout_pair");
    }

    private PaymentAttemptEntity createPayment(PaymentProvider provider, String checkoutId, String checkoutUrl) {
        return PaymentAttemptEntity.builder().orderId(UUID.randomUUID()).provider(provider)
                .amount(new BigDecimal("247.00")).status(PaymentStatus.PROCESSING)
                .providerCheckoutId(checkoutId).checkoutUrl(checkoutUrl).build();
    }
}
