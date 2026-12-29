package com.matchingengine.model;

import java.util.Objects;

/**
 * Immutable representation of a trading order.
 *
 * <p>All monetary and size values use integer {@code long} minor units/ticks
 * to avoid floating-point rounding errors and GC overhead.
 */
public record Order(
        long orderId,
        String accountId,
        String symbol,
        OrderSide side,
        OrderType type,
        long priceTicks,
        long quantity,
        long remainingQuantity,
        OrderStatus status,
        long sequenceNumber,
        long timestampNanos
) {
    public Order {
        if (orderId <= 0) {
            throw new IllegalArgumentException("orderId must be positive: " + orderId);
        }
        requireNonBlank(accountId, "accountId");
        requireNonBlank(symbol, "symbol");
        Objects.requireNonNull(side, "side must not be null");
        Objects.requireNonNull(type, "type must not be null");
        Objects.requireNonNull(status, "status must not be null");

        if (type == OrderType.LIMIT && priceTicks <= 0) {
            throw new IllegalArgumentException("LIMIT order priceTicks must be positive: " + priceTicks);
        }
        if (type == OrderType.MARKET && priceTicks != 0) {
            throw new IllegalArgumentException("MARKET order priceTicks must be 0: " + priceTicks);
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive: " + quantity);
        }
        if (remainingQuantity < 0 || remainingQuantity > quantity) {
            throw new IllegalArgumentException(
                    "remainingQuantity must be in [0, " + quantity + "]: " + remainingQuantity);
        }
        if (sequenceNumber < 0) {
            throw new IllegalArgumentException("sequenceNumber must be non-negative: " + sequenceNumber);
        }
        if (timestampNanos < 0) {
            throw new IllegalArgumentException("timestampNanos must be non-negative: " + timestampNanos);
        }
        validateStatusInvariant(status, quantity, remainingQuantity);
    }

    /**
     * Creates a new {@link OrderType#LIMIT} order in {@link OrderStatus#NEW} state.
     */
    public static Order limit(
            long orderId,
            String accountId,
            String symbol,
            OrderSide side,
            long priceTicks,
            long quantity,
            long sequenceNumber,
            long timestampNanos
    ) {
        return new Order(
                orderId,
                accountId,
                symbol,
                side,
                OrderType.LIMIT,
                priceTicks,
                quantity,
                quantity,
                OrderStatus.NEW,
                sequenceNumber,
                timestampNanos
        );
    }

    /**
     * Creates a new {@link OrderType#MARKET} order in {@link OrderStatus#NEW} state.
     */
    public static Order market(
            long orderId,
            String accountId,
            String symbol,
            OrderSide side,
            long quantity,
            long sequenceNumber,
            long timestampNanos
    ) {
        return new Order(
                orderId,
                accountId,
                symbol,
                side,
                OrderType.MARKET,
                0L,
                quantity,
                quantity,
                OrderStatus.NEW,
                sequenceNumber,
                timestampNanos
        );
    }

    /**
     * Returns the cumulative filled quantity.
     */
    public long filledQuantity() {
        return quantity - remainingQuantity;
    }

    /**
     * Returns {@code true} if the order can still match or be cancelled.
     */
    public boolean isActive() {
        return status.isActive();
    }

    /**
     * Returns {@code true} if the order has been completely filled.
     */
    public boolean isFilled() {
        return status == OrderStatus.FILLED;
    }

    /**
     * Returns a new order reflecting an execution of {@code fillQuantity}.
     */
    public Order withFill(long fillQuantity) {
        if (!isActive()) {
            throw new IllegalStateException("Cannot fill order in status: " + status);
        }
        if (fillQuantity <= 0 || fillQuantity > remainingQuantity) {
            throw new IllegalArgumentException(
                    "fillQuantity must be in [1, " + remainingQuantity + "]: " + fillQuantity);
        }
        long updatedRemaining = remainingQuantity - fillQuantity;
        OrderStatus updatedStatus = updatedRemaining == 0 ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
        return new Order(
                orderId,
                accountId,
                symbol,
                side,
                type,
                priceTicks,
                quantity,
                updatedRemaining,
                updatedStatus,
                sequenceNumber,
                timestampNanos
        );
    }

    /**
     * Returns a new order marked as {@link OrderStatus#CANCELLED}.
     */
    public Order withCancelled() {
        if (!isActive()) {
            throw new IllegalStateException("Cannot cancel order in status: " + status);
        }
        return new Order(
                orderId,
                accountId,
                symbol,
                side,
                type,
                priceTicks,
                quantity,
                remainingQuantity,
                OrderStatus.CANCELLED,
                sequenceNumber,
                timestampNanos
        );
    }

    /**
     * Returns a new order marked as {@link OrderStatus#REJECTED}.
     */
    public Order withRejected() {
        if (status != OrderStatus.NEW) {
            throw new IllegalStateException("Cannot reject order in status: " + status);
        }
        return new Order(
                orderId,
                accountId,
                symbol,
                side,
                type,
                priceTicks,
                quantity,
                remainingQuantity,
                OrderStatus.REJECTED,
                sequenceNumber,
                timestampNanos
        );
    }

    private static void validateStatusInvariant(OrderStatus status, long quantity, long remainingQuantity) {
        boolean valid = switch (status) {
            case NEW, REJECTED -> remainingQuantity == quantity;
            case PARTIALLY_FILLED -> remainingQuantity > 0 && remainingQuantity < quantity;
            case FILLED -> remainingQuantity == 0;
            case CANCELLED -> remainingQuantity > 0;
        };
        if (!valid) {
            throw new IllegalArgumentException(
                    "Invalid status " + status + " for quantity=" + quantity
                            + ", remainingQuantity=" + remainingQuantity);
        }
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
    }
}
