package com.matchingengine.ledger;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable result of auditing a {@link DoubleEntryLedger} against its append-only journal.
 *
 * @param valid                  {@code true} when all double-entry, replay, and sequence invariants hold
 * @param totalEntries           total number of entries audited
 * @param totalTradesSettled     total distinct trades present in the journal
 * @param netAssetDeltas         sum of signed amounts per asset across all accounts (must all be {@code 0})
 * @param totalUserSupplyByAsset net asset balances held outside the system treasury account
 * @param violations             list of invariant violation descriptions (empty when valid)
 */
public record LedgerInvariantReport(
        boolean valid,
        long totalEntries,
        long totalTradesSettled,
        Map<String, Long> netAssetDeltas,
        Map<String, Long> totalUserSupplyByAsset,
        List<String> violations
) {
    public LedgerInvariantReport {
        if (totalEntries < 0) {
            throw new IllegalArgumentException("totalEntries must be non-negative: " + totalEntries);
        }
        if (totalTradesSettled < 0) {
            throw new IllegalArgumentException("totalTradesSettled must be non-negative: " + totalTradesSettled);
        }
        netAssetDeltas = Map.copyOf(Objects.requireNonNull(netAssetDeltas, "netAssetDeltas must not be null"));
        totalUserSupplyByAsset = Map.copyOf(
                Objects.requireNonNull(totalUserSupplyByAsset, "totalUserSupplyByAsset must not be null"));
        violations = List.copyOf(Objects.requireNonNull(violations, "violations must not be null"));
    }
}
