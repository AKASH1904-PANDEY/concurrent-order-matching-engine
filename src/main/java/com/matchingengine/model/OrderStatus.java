package com.matchingengine.model;

/**
 * Lifecycle status of an order.
 */
public enum OrderStatus {
    NEW,
    PARTIALLY_FILLED,
    FILLED,
    CANCELLED,
    REJECTED;

    /**
     * Returns {@code true} if the order can no longer be matched or cancelled.
     */
    public boolean isTerminal() {
        return this == FILLED || this == CANCELLED || this == REJECTED;
    }

    /**
     * Returns {@code true} if the order is eligible for matching or cancellation.
     */
    public boolean isActive() {
        return this == NEW || this == PARTIALLY_FILLED;
    }
}
