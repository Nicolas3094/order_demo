package com.orders.messages.orders_demo.app.payment.api;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Represents the status that a refund payment can have.
 */
public enum RefundStatus {
    CREATED("created"),
    PENDING("pending"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    REQUIRES_ACTION("requires_action"),
    CANCELLED("canceled"),
    UNKNOWN("unknown");

    private static final Map<String, RefundStatus> MAP_NAME_TO_STATUS = Arrays.stream(RefundStatus.values())
            .collect(Collectors.toMap(RefundStatus::getName, Function.identity()));

    private final String name;

    public String getName() {
        return name;
    }

    private RefundStatus(String name) {
        this.name = name;
    }

    public static RefundStatus getFromName(String name) {
        return MAP_NAME_TO_STATUS.getOrDefault(name, UNKNOWN);
    }

    @Override
    public String toString() {
        return name;
    }

}
