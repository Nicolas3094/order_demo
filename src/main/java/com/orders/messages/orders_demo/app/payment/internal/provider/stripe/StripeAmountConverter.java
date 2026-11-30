package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.math.BigDecimal;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.orders.messages.orders_demo.app.common.enums.Currency;

/** Converts payment amounts to Stripe's integer minor units without currency exchange. */
@Component
public class StripeAmountConverter {

    /**
     * Converts a positive amount using the decimal places supported for its currency.
     * MXN, USD, and EUR use two decimal places; extra trailing zeros are accepted.
     * Does not round fractional minor units or enforce Stripe's charge limits.
     *
     * @param amount payment amount in major units, such as 12.50
     * @param currency currency stored on the payment attempt
     * @return the exact amount in minor units, such as 1250
     * @throws NullPointerException if amount or currency is null
     * @throws IllegalArgumentException if the amount is not positive, contains fractional
     *         minor units, or exceeds the range of a long
     */
    public long toMinorUnits(BigDecimal amount, Currency currency) {
        Objects.requireNonNull(amount, "Amount is required.");
        Objects.requireNonNull(currency, "Currency is required.");

        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be greater than zero.");
        }

        int decimalPlaces = switch (currency) {
            case MXN, USD, EUR -> 2;
        };

        try {
            return amount.movePointRight(decimalPlaces).longValueExact();
        } catch (ArithmeticException conversionFailure) {
            throw new IllegalArgumentException(
                    "Amount must be exactly representable in minor units within the range of a long.",
                    conversionFailure);
        }
    }
}
