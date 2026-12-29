package com.matchingengine.model;

import java.util.Objects;

/**
 * Immutable record of a matched execution between a buy order and a sell order.
 *
 * <p>All price and quantity values use integer {@code long} minor units/ticks.
 */
public record Trade(
        long tradeId,
        String symbol,
        long buyOrderId,
        long sellOrderId,
        String buyerAccountId,
        String sellerAccountId,
        long priceTicks,
        long quantity,
        OrderSide aggressorSide,
        long timestampNanos
) {
    public Trade {
        if (tradeId <= 0) {
            throw new IllegalArgumentException("tradeId must be positive: " + tradeId);
        }
        requireNonBlank(symbol, "symbol");
        if (buyOrderId <= 0) {
            throw new IllegalArgumentException("buyOrderId must be positive: " + buyOrderId);
        }
        if (sellOrderId <= 0) {
            throw new IllegalArgumentException("sellOrderId must be positive: " + sellOrderId);
        }
        if (buyOrderId == sellOrderId) {
            throw new IllegalArgumentException("buyOrderId and sellOrderId must differ: " + buyOrderId);
        }
        requireNonBlank(buyerAccountId, "buyerAccountId");
        requireNonBlank(sellerAccountId, "sellerAccountId");
        if (priceTicks <= 0) {
            throw new IllegalArgumentException("priceTicks must be positive: " + priceTicks);
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive: " + quantity);
        }
        Objects.requireNonNull(aggressorSide, "aggressorSide must not be null");
        if (timestampNanos < 0) {
            throw new IllegalArgumentException("timestampNanos must be non-negative: " + timestampNanos);
        }
    }

    /**
     * Returns the exact trade notional ({@code priceTicks * quantity}) in minor units,
     * throwing {@link ArithmeticException} on overflow.
     */
    public long notionalTicks() {
        return Math.multiplyExact(priceTicks, quantity);
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
    }
}
