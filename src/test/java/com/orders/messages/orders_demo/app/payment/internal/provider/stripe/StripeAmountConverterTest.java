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
    @EnumSource(value = Currency.class, names = "UNKNOWN", mode = EnumSource.Mode.EXCLUDE)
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

    @ParameterizedTest
    @EnumSource(value = Currency.class, names = "UNKNOWN", mode = EnumSource.Mode.EXCLUDE)
    void toMajorUnits_WhenCurrencyIsSupported_ShouldConvertUsingTwoDecimalPlaces(Currency currency) {
        long amountInMinorUnits = 12345L;
        String stripeCurrency = currency.getName();

        var paymentAmount = stripeAmountConverter.toMajorUnits(amountInMinorUnits, stripeCurrency);

        assertThat(paymentAmount).isEqualTo(new BigDecimal("123.45"));
    }

    @ParameterizedTest
    @CsvSource({
            "15000, 150.00",
            "1250, 12.50",
            "99, 0.99",
            "1, 0.01",
            "100, 1.00"
    })
    void toMajorUnits_WhenAmountIsPositive_ShouldPreserveExactValueAndScale(
            long amountInMinorUnits, String expectedAmount) {
        var paymentAmount = stripeAmountConverter.toMajorUnits(amountInMinorUnits, "mxn");

        assertThat(paymentAmount).isEqualTo(new BigDecimal(expectedAmount));
        assertThat(paymentAmount.scale()).isEqualTo(2);
    }

    @Test
    void toMajorUnits_WhenAmountReachesLongLimit_ShouldConvertWithoutLosingPrecision() {
        long amountInMinorUnits = Long.MAX_VALUE;

        var paymentAmount = stripeAmountConverter.toMajorUnits(amountInMinorUnits, "usd");

        assertThat(paymentAmount).isEqualTo(new BigDecimal("92233720368547758.07"));
    }

    @ParameterizedTest
    @ValueSource(longs = { 0L, -1L, Long.MIN_VALUE })
    void toMajorUnits_WhenAmountIsNotPositive_ShouldReject(long amountInMinorUnits) {
        assertThatThrownBy(() -> stripeAmountConverter.toMajorUnits(amountInMinorUnits, "mxn"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Amount must be greater than zero.");
    }

    @Test
    void toMajorUnits_WhenCurrencyIsNull_ShouldReject() {
        long amountInMinorUnits = 1250L;

        assertThatThrownBy(() -> stripeAmountConverter.toMajorUnits(amountInMinorUnits, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("Currency is required.");
    }

    @Test
    void toMajorUnits_WhenCurrencyIsUnknown_ShouldReject() {
        long amountInMinorUnits = 1250L;

        assertThatThrownBy(() -> stripeAmountConverter.toMajorUnits(amountInMinorUnits, Currency.UNKNOWN.toString()))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("Unimplemented case: " + Currency.UNKNOWN);
    }

    @Test
    void toMinorUnits_WhenCurrencyIsUnknown_ShouldReject() {
        var paymentAmount = new BigDecimal("12.50");

        assertThatThrownBy(() -> stripeAmountConverter.toMinorUnits(paymentAmount, Currency.UNKNOWN))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessage("Unimplemented case: " + Currency.UNKNOWN);
    }

    @ParameterizedTest
    @ValueSource(longs = { 1L, 1250L, 12345L, Long.MAX_VALUE })
    void toMajorUnits_WhenConvertedBackToMinorUnits_ShouldKeepOriginalAmount(long amountInMinorUnits) {
        var paymentAmount = stripeAmountConverter.toMajorUnits(amountInMinorUnits, "eur");

        long restoredAmountInMinorUnits = stripeAmountConverter.toMinorUnits(paymentAmount, Currency.EUR);

        assertThat(restoredAmountInMinorUnits).isEqualTo(amountInMinorUnits);
    }

}
