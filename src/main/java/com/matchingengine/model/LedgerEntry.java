package com.matchingengine.model;

import java.util.Objects;

/**
 * Immutable single leg of a double-entry ledger posting.
 *
 * <p>Amounts are strictly positive {@code long} minor units; balance impact is
 * encoded by {@link EntryDirection} ({@code DEBIT} subtracts, {@code CREDIT} adds).
 */
public record LedgerEntry(
        long entryId,
        long tradeId,
        String accountId,
        String asset,
        EntryDirection direction,
        long amount,
        long timestampNanos
) {
    /**
     * Direction of a double-entry posting on an account balance.
     */
    public enum EntryDirection {
        DEBIT,
        CREDIT
    }

    public LedgerEntry {
        if (entryId <= 0) {
            throw new IllegalArgumentException("entryId must be positive: " + entryId);
        }
        if (tradeId < 0) {
            throw new IllegalArgumentException("tradeId must be non-negative: " + tradeId);
        }
        requireNonBlank(accountId, "accountId");
        requireNonBlank(asset, "asset");
        Objects.requireNonNull(direction, "direction must not be null");
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive: " + amount);
        }
        if (timestampNanos < 0) {
            throw new IllegalArgumentException("timestampNanos must be non-negative: " + timestampNanos);
        }
    }

    /**
     * Creates a {@link EntryDirection#DEBIT} entry.
     */
    public static LedgerEntry debit(
            long entryId,
            long tradeId,
            String accountId,
            String asset,
            long amount,
            long timestampNanos
    ) {
        return new LedgerEntry(entryId, tradeId, accountId, asset, EntryDirection.DEBIT, amount, timestampNanos);
    }

    /**
     * Creates a {@link EntryDirection#CREDIT} entry.
     */
    public static LedgerEntry credit(
            long entryId,
            long tradeId,
            String accountId,
            String asset,
            long amount,
            long timestampNanos
    ) {
        return new LedgerEntry(entryId, tradeId, accountId, asset, EntryDirection.CREDIT, amount, timestampNanos);
    }

    /**
     * Returns the signed impact on the account balance: {@code +amount} for
     * {@link EntryDirection#CREDIT} and {@code -amount} for {@link EntryDirection#DEBIT}.
     */
    public long signedAmount() {
        return direction == EntryDirection.CREDIT ? amount : Math.negateExact(amount);
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
    }
}
