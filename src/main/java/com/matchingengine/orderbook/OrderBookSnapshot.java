package com.matchingengine.orderbook;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Immutable Level-2 market depth snapshot of an {@link OrderBook}.
 *
 * @param symbol          instrument symbol
 * @param bids            bid levels ordered descending by price
 * @param asks            ask levels ordered ascending by price
 * @param totalOrderCount total resting orders across the entire book
 */
public record OrderBookSnapshot(
        String symbol,
        List<PriceLevelSnapshot> bids,
        List<PriceLevelSnapshot> asks,
        int totalOrderCount
) {
    /**
     * Aggregated view of a single price level.
     *
     * @param priceTicks    price in integer ticks
     * @param totalQuantity sum of remaining quantities at this price level
     * @param orderCount    number of resting orders at this price level
     */
    public record PriceLevelSnapshot(long priceTicks, long totalQuantity, int orderCount) {
        public PriceLevelSnapshot {
            if (priceTicks <= 0) {
                throw new IllegalArgumentException("priceTicks must be positive: " + priceTicks);
            }
            if (totalQuantity <= 0) {
                throw new IllegalArgumentException("totalQuantity must be positive: " + totalQuantity);
            }
            if (orderCount <= 0) {
                throw new IllegalArgumentException("orderCount must be positive: " + orderCount);
            }
        }
    }

    public OrderBookSnapshot {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol must not be null or blank");
        }
        bids = List.copyOf(Objects.requireNonNull(bids, "bids must not be null"));
        asks = List.copyOf(Objects.requireNonNull(asks, "asks must not be null"));
        if (totalOrderCount < 0) {
            throw new IllegalArgumentException("totalOrderCount must be non-negative: " + totalOrderCount);
        }
    }

    /**
     * Returns the highest bid price in ticks, if any.
     */
    public OptionalLong bestBid() {
        return bids.isEmpty() ? OptionalLong.empty() : OptionalLong.of(bids.get(0).priceTicks());
    }

    /**
     * Returns the lowest ask price in ticks, if any.
     */
    public OptionalLong bestAsk() {
        return asks.isEmpty() ? OptionalLong.empty() : OptionalLong.of(asks.get(0).priceTicks());
    }

    /**
     * Returns the top-of-book spread ({@code bestAsk - bestBid}) when both sides are non-empty.
     */
    public OptionalLong spreadTicks() {
        if (bids.isEmpty() || asks.isEmpty()) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(Math.subtractExact(asks.get(0).priceTicks(), bids.get(0).priceTicks()));
    }
}
