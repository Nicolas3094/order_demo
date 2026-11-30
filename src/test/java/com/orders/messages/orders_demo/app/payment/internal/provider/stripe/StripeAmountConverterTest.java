package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.orders.messages.orders_demo.app.common.enums.Currency;

class StripeAmountConverterTest {
    private final StripeAmountConverter stripeAmountConverter = new StripeAmountConverter();

    @ParameterizedTest
    @EnumSource(Currency.class)
    void toMinorUnits_WhenCurrencyIsSupported_ShouldConvertUsingTwoDecimalPlaces(Currency currency) {
        var paymentAmount = new BigDecimal("123.45");

        long amountInMinorUnits = stripeAmountConverter.toMinorUnits(paymentAmount, currency);

        assertThat(amountInMinorUnits).isEqualTo(12345L);
    }

    @ParameterizedTest
    @CsvSource({
            "150.00, 15000",
            "12.50, 1250",
            "0.99, 99",
            "0.01, 1",
            "1, 100",
            "12.5000, 1250",
            "1E+2, 10000"
    })
    void toMinorUnits_WhenAmountIsExactlyRepresentable_ShouldPreserveItsValue(String amount, long expectedMinorUnits) {
        var paymentAmount = new BigDecimal(amount);

        long amountInMinorUnits = stripeAmountConverter.toMinorUnits(paymentAmount, Currency.MXN);

        assertThat(amountInMinorUnits).isEqualTo(expectedMinorUnits);
    }

    @Test
    void toMinorUnits_WhenAmountReachesLongLimit_ShouldReturnMaximumLongValue() {
        var paymentAmount = new BigDecimal("92233720368547758.07");

        long amountInMinorUnits = stripeAmountConverter.toMinorUnits(paymentAmount, Currency.USD);

        assertThat(amountInMinorUnits).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void toMinorUnits_WhenAmountIsNull_ShouldReject() {
        assertThatThrownBy(() -> stripeAmountConverter.toMinorUnits(null, Currency.MXN))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("Amount is required.");
    }

    @Test
    void toMinorUnits_WhenCurrencyIsNull_ShouldReject() {
        var paymentAmount = new BigDecimal("12.50");

        assertThatThrownBy(() -> stripeAmountConverter.toMinorUnits(paymentAmount, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("Currency is required.");
    }

    @ParameterizedTest
    @ValueSource(strings = { "0", "0.00", "-0.01" })
    void toMinorUnits_WhenAmountIsNotPositive_ShouldReject(String amount) {
        var paymentAmount = new BigDecimal(amount);

        assertThatThrownBy(() -> stripeAmountConverter.toMinorUnits(paymentAmount, Currency.MXN))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount must be greater than zero.");
    }

    @ParameterizedTest
    @ValueSource(strings = { "0.001", "1.234", "12.345" })
    void toMinorUnits_WhenAmountContainsFractionalMinorUnits_ShouldRejectWithoutRounding(String amount) {
        var paymentAmount = new BigDecimal(amount);

        assertThatThrownBy(() -> stripeAmountConverter.toMinorUnits(paymentAmount, Currency.EUR))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount must be exactly representable in minor units within the range of a long.")
                .hasCauseInstanceOf(ArithmeticException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = { "92233720368547758.08", "1E+30" })
    void toMinorUnits_WhenAmountOverflowsLong_ShouldRejectWithoutTruncating(String amount) {
        var paymentAmount = new BigDecimal(amount);

        assertThatThrownBy(() -> stripeAmountConverter.toMinorUnits(paymentAmount, Currency.USD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount must be exactly representable in minor units within the range of a long.")
                .hasCauseInstanceOf(ArithmeticException.class);
    }
}
