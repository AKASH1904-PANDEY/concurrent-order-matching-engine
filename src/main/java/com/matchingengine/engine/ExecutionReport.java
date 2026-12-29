package com.matchingengine.engine;

import com.matchingengine.model.LedgerEntry;
import com.matchingengine.model.Order;
import com.matchingengine.model.Trade;

import java.util.List;
import java.util.Objects;

/**
 * Immutable result returned by {@link MatchingEngine} after processing an order.
 *
 * @param finalOrder         resulting immutable state of the submitted order
 * @param trades             trades generated during matching
 * @param ledgerEntries      balanced double-entry postings committed for those trades
 * @param updatedMakerOrders updated immutable states of resting orders matched against
 * @param latencyNanos       end-to-end matching + settlement latency in nanoseconds
 */
public record ExecutionReport(
        Order finalOrder,
        List<Trade> trades,
        List<LedgerEntry> ledgerEntries,
        List<Order> updatedMakerOrders,
        long latencyNanos
) {
    public ExecutionReport {
        Objects.requireNonNull(finalOrder, "finalOrder must not be null");
        trades = List.copyOf(Objects.requireNonNull(trades, "trades must not be null"));
        ledgerEntries = List.copyOf(Objects.requireNonNull(ledgerEntries, "ledgerEntries must not be null"));
        updatedMakerOrders = List.copyOf(
                Objects.requireNonNull(updatedMakerOrders, "updatedMakerOrders must not be null"));
        if (latencyNanos < 0) {
            throw new IllegalArgumentException("latencyNanos must be non-negative: " + latencyNanos);
        }
    }
}
