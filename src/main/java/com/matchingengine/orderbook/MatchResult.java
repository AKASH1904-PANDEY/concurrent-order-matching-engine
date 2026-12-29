package com.matchingengine.orderbook;

import com.matchingengine.model.Order;
import com.matchingengine.model.OrderType;
import com.matchingengine.model.Trade;

import java.util.List;
import java.util.Objects;

/**
 * Immutable outcome of submitting an order to an {@link OrderBook}.
 *
 * @param finalOrder           the incoming order after matching (resting, filled, or cancelled remainder)
 * @param trades               executed trades in chronological match order
 * @param updatedMakerOrders   updated immutable snapshots of each resting order matched against
 * @param cancelledMakerOrders resting orders cancelled due to self-trade prevention
 */
public record MatchResult(
        Order finalOrder,
        List<Trade> trades,
        List<Order> updatedMakerOrders,
        List<Order> cancelledMakerOrders
) {
    /**
     * Backwards-compatible constructor with no STP-cancelled maker orders.
     */
    public MatchResult(Order finalOrder, List<Trade> trades, List<Order> updatedMakerOrders) {
        this(finalOrder, trades, updatedMakerOrders, List.of());
    }

    public MatchResult {
        Objects.requireNonNull(finalOrder, "finalOrder must not be null");
        trades = List.copyOf(Objects.requireNonNull(trades, "trades must not be null"));
        updatedMakerOrders = List.copyOf(
                Objects.requireNonNull(updatedMakerOrders, "updatedMakerOrders must not be null"));
        cancelledMakerOrders = List.copyOf(
                Objects.requireNonNull(cancelledMakerOrders, "cancelledMakerOrders must not be null"));
    }

    /**
     * Returns {@code true} if the incoming order is currently resting on the book.
     */
    public boolean isRestingOnBook() {
        return finalOrder.type() == OrderType.LIMIT && finalOrder.isActive();
    }

    /**
     * Returns total quantity filled during this submission.
     */
    public long totalFilledQuantity() {
        return finalOrder.filledQuantity();
    }
}
