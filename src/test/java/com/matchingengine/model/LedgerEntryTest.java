package com.matchingengine.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LedgerEntryTest {

    @Test
    void debitAndCreditProduceOppositeSignedAmounts() {
        LedgerEntry debit = LedgerEntry.debit(1L, 10L, "buyer-1", "USD", 50_000L, 100L);
        LedgerEntry credit = LedgerEntry.credit(2L, 10L, "seller-1", "USD", 50_000L, 100L);

        assertEquals(LedgerEntry.EntryDirection.DEBIT, debit.direction());
        assertEquals(-50_000L, debit.signedAmount());
        assertEquals(LedgerEntry.EntryDirection.CREDIT, credit.direction());
        assertEquals(50_000L, credit.signedAmount());
        assertEquals(0L, debit.signedAmount() + credit.signedAmount());
    }

    @Test
    void allowsZeroTradeIdForFundingAdjustments() {
        LedgerEntry deposit = LedgerEntry.credit(1L, 0L, "acct-1", "USD", 1_000_000L, 0L);

        assertEquals(0L, deposit.tradeId());
        assertEquals(1_000_000L, deposit.signedAmount());
    }

    @Test
    void doubleEntryLegsForTradeConserveBothCashAndAsset() {
        LedgerEntry buyerCashDebit = LedgerEntry.debit(1L, 42L, "buyer", "USD", 150_000L, 500L);
        LedgerEntry sellerCashCredit = LedgerEntry.credit(2L, 42L, "seller", "USD", 150_000L, 500L);
        LedgerEntry sellerAssetDebit = LedgerEntry.debit(3L, 42L, "seller", "AAPL", 10L, 500L);
        LedgerEntry buyerAssetCredit = LedgerEntry.credit(4L, 42L, "buyer", "AAPL", 10L, 500L);

        assertEquals(0L, buyerCashDebit.signedAmount() + sellerCashCredit.signedAmount());
        assertEquals(0L, sellerAssetDebit.signedAmount() + buyerAssetCredit.signedAmount());
    }

    @Test
    void handlesMaxLongAmountWithoutOverflow() {
        LedgerEntry debit = LedgerEntry.debit(1L, 1L, "acct-1", "USD", Long.MAX_VALUE, 0L);
        LedgerEntry credit = LedgerEntry.credit(2L, 1L, "acct-2", "USD", Long.MAX_VALUE, 0L);

        assertEquals(-Long.MAX_VALUE, debit.signedAmount());
        assertEquals(Long.MAX_VALUE, credit.signedAmount());
        assertEquals(0L, debit.signedAmount() + credit.signedAmount());
    }

    @Test
    void rejectsInvalidConstructorArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.debit(0L, 1L, "a", "USD", 10L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.debit(1L, -1L, "a", "USD", 10L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.debit(1L, 1L, "  ", "USD", 10L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.debit(1L, 1L, "a", null, 10L, 0L));
        assertThrows(NullPointerException.class,
                () -> new LedgerEntry(1L, 1L, "a", "USD", null, 10L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.credit(1L, 1L, "a", "USD", 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.credit(1L, 1L, "a", "USD", -10L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> LedgerEntry.credit(1L, 1L, "a", "USD", 10L, -1L));
    }
}
