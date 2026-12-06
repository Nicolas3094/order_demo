package com.orders.messages.orders_demo.app.payment.internal.provider.stripe;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

public enum StripeRefundStatus {
    PENDING("pending"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    REQUIRES_ACTION("requires_action"),
    CANCELED("canceled"),
    UNKNOWN("unknown");

    private static final Map<String, StripeRefundStatus> NAME_TO_OBJECT = Arrays.stream(StripeRefundStatus.values())
            .collect(Collectors.toMap(StripeRefundStatus::getName, Function.identity()));

    private final String name;

    public String getName() {
        return name;
    }

    StripeRefundStatus(String name) {
        this.name = name;
    }

    public static StripeRefundStatus fromName(String name) {
        return NAME_TO_OBJECT.getOrDefault(name, UNKNOWN);
    }

    @Override
    public String toString() {
        return this.name;
    }

}
