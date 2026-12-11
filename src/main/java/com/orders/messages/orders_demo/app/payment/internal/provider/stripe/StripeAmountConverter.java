package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.math.BigDecimal;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.common.enums.Currency;

/** Converts amounts between major currency units and Stripe minor units without currency exchange. */
@Component
public class StripeAmountConverter {

    /**
     * Converts a positive amount using the decimal places supported for its currency.
     * MXN, USD, and EUR use two decimal places; extra trailing zeros are accepted.
     * Does not round fractional minor units or enforce Stripe's charge limits.
     *
     * @param amount   payment amount in major units, such as 12.50
     * @param currency currency stored on the payment attempt
     * @return the exact amount in minor units, such as 1250
     * @throws NullPointerException     if amount or currency is null
     * @throws IllegalArgumentException if the amount is not positive, contains fractional
     *                                  minor units, or exceeds the range of a long
     */
    public long toMinorUnits(BigDecimal amount, Currency currency) {
        Objects.requireNonNull(amount, "Amount is required.");
        Objects.requireNonNull(currency, "Currency is required.");

        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }

        int decimalPlaces = decimalPlacesFor(currency);

        try {
            return amount.movePointRight(decimalPlaces).longValueExact();
        } catch (ArithmeticException conversionFailure) {
            throw new IllegalArgumentException(
                    "Amount must be exactly representable in minor units within the range of a long.",
                    conversionFailure);
        }
    }

    /**
     * Converts a positive Stripe amount to major currency units without rounding.
     * MXN, USD, and EUR use two decimal places, so 1250 becomes 12.50.
     *
     * @param amountInMinorUnits amount returned by Stripe, such as 1250
     * @param currency           currency associated with the amount
     * @return the exact decimal amount with the currency's scale
     * @throws NullPointerException          if currency is null
     * @throws IllegalArgumentException      if the amount is not positive
     * @throws UnsupportedOperationException if the currency is not supported
     */
    public BigDecimal toMajorUnits(long amountInMinorUnits, String currency) {
        Objects.requireNonNull(currency, "Currency is required.");

        var currentCurrency = Currency.getFromName(currency);

        if (currentCurrency == Currency.UNKNOWN) {
            throw new UnsupportedOperationException("Unimplemented case: " + currentCurrency);
        }

        if (amountInMinorUnits <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }

        return BigDecimal.valueOf(amountInMinorUnits, decimalPlacesFor(currentCurrency));
    }

    private int decimalPlacesFor(Currency currency) {
        return switch (currency) {
            case MXN, USD, EUR -> 2;
            case UNKNOWN -> throw new UnsupportedOperationException("Unimplemented case: " + currency);
        };
    }

}
