package com.orders.messages.orders_demo.app.common.enums;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public enum Currency {
    MXN("mxn"),
    USD("usd"),
    EUR("eur"),
    UNKNOWN("unknown");

    private static final Map<String, Currency> MAP_NAME_TO_CURRENCY = Arrays
            .stream(Currency.values())
            .collect(Collectors.toMap(Currency::getName, Function.identity()));
    private final String name;

    public String getName() {
        return name;
    }

    private Currency(String name) {
        this.name = name;
    }

    public static Currency getFromName(String name) {
        return MAP_NAME_TO_CURRENCY.getOrDefault(name, UNKNOWN);
    }

}
