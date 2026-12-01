package com.orders.messages.orders_demo.app.payment.internal.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.orders.messages.orders_demo.app.payment.internal.PaymentAttemptEntity;
import com.orders.messages.orders_demo.app.payment.internal.PaymentStatus;
import com.orders.messages.orders_demo.app.payment.internal.exceptions.InvalidPaymentStateException;
import com.orders.messages.orders_demo.app.payment.internal.provider.PaymentProvider;

class PaymentCheckoutAssociationEntityTest {
    private static final String CHECKOUT_ID = "cs_test_local";
    private static final String CHECKOUT_URL = "https://checkout.stripe.test/local";

    @Test
    void associateCheckout_ShouldAssignBothValuesWithoutChangingProviderReferenceOrStatus() {
        var paymentAttempt = createProcessingPayment();

        paymentAttempt.associateCheckout(CHECKOUT_ID, CHECKOUT_URL);

        assertThat(paymentAttempt.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
        assertThat(paymentAttempt.getCheckoutUrl()).isEqualTo(CHECKOUT_URL);
        assertThat(paymentAttempt.getProviderRef()).isNull();
        assertThat(paymentAttempt.getStatus()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void associateCheckout_WhenSamePairIsRepeated_ShouldKeepAssociation() {
        var paymentAttempt = createProcessingPayment();
        paymentAttempt.associateCheckout(CHECKOUT_ID, CHECKOUT_URL);

        paymentAttempt.associateCheckout(CHECKOUT_ID, CHECKOUT_URL);

        assertThat(paymentAttempt.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
        assertThat(paymentAttempt.getCheckoutUrl()).isEqualTo(CHECKOUT_URL);
    }

    @ParameterizedTest
    @CsvSource({ "cs_test_other, https://checkout.stripe.test/local",
            "cs_test_local, https://checkout.stripe.test/other" })
    void associateCheckout_WhenExistingAssociationDiffers_ShouldRejectWithoutReplacingIt(String checkoutId,
            String checkoutUrl) {
        var paymentAttempt = createProcessingPayment();
        paymentAttempt.associateCheckout(CHECKOUT_ID, CHECKOUT_URL);

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(checkoutId, checkoutUrl))
                .isInstanceOf(InvalidPaymentStateException.class);

        assertThat(paymentAttempt.getProviderCheckoutId()).isEqualTo(CHECKOUT_ID);
        assertThat(paymentAttempt.getCheckoutUrl()).isEqualTo(CHECKOUT_URL);
    }

    @ParameterizedTest
    @EnumSource(value = PaymentStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "PROCESSING")
    void associateCheckout_WhenPaymentIsNotProcessing_ShouldRejectWithoutAssigning(PaymentStatus status) {
        var paymentAttempt = PaymentAttemptEntity.builder().orderId(UUID.randomUUID()).status(status).build();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(CHECKOUT_ID, CHECKOUT_URL))
                .isInstanceOf(InvalidPaymentStateException.class);

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " " })
    void associateCheckout_WhenIdIsInvalid_ShouldRejectBeforeAssigningAnything(String checkoutId) {
        var paymentAttempt = createProcessingPayment();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(checkoutId, CHECKOUT_URL))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", " " })
    void associateCheckout_WhenUrlIsInvalid_ShouldNotAssignTheValidId(String checkoutUrl) {
        var paymentAttempt = createProcessingPayment();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(CHECKOUT_ID, checkoutUrl))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    @Test
    void builder_WhenOnlyCheckoutIdIsProvided_ShouldRejectIncompleteAssociation() {
        assertThatThrownBy(
                () -> PaymentAttemptEntity.builder().orderId(UUID.randomUUID()).providerCheckoutId(CHECKOUT_ID).build())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void builder_WhenOnlyCheckoutUrlIsProvided_ShouldRejectIncompleteAssociation() {
        assertThatThrownBy(
                () -> PaymentAttemptEntity.builder().orderId(UUID.randomUUID()).checkoutUrl(CHECKOUT_URL).build())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void associateCheckout_WhenIdExceedsColumnLength_ShouldReject() {
        var paymentAttempt = createProcessingPayment();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout("x".repeat(256), CHECKOUT_URL))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    @Test
    void associateCheckout_WhenUrlExceedsColumnLength_ShouldReject() {
        var paymentAttempt = createProcessingPayment();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(CHECKOUT_ID, "x".repeat(4097)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    @Test
    void associateCheckout_WhenIdIsNull_ShouldRejectWithoutAssigning() {
        var paymentAttempt = createProcessingPayment();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(null, CHECKOUT_URL))
                .isInstanceOf(NullPointerException.class).hasMessage("Provider checkout ID is required.");

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    @Test
    void associateCheckout_WhenUrlIsNull_ShouldNotAssignValidId() {
        var paymentAttempt = createProcessingPayment();

        assertThatThrownBy(() -> paymentAttempt.associateCheckout(CHECKOUT_ID, null))
                .isInstanceOf(NullPointerException.class).hasMessage("Checkout URL is required.");

        assertThat(paymentAttempt.getProviderCheckoutId()).isNull();
        assertThat(paymentAttempt.getCheckoutUrl()).isNull();
    }

    private PaymentAttemptEntity createProcessingPayment() {
        return PaymentAttemptEntity.builder().orderId(UUID.randomUUID()).provider(PaymentProvider.STRIPE)
                .status(PaymentStatus.PROCESSING).build();
    }
}
