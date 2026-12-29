package com.matchingengine.ledger;

import com.matchingengine.model.LedgerEntry;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.Trade;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DoubleEntryLedgerTest {

    @Test
    void depositsAndTradeSettlementMaintainExactDoubleEntryBalance() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger()) {
            ledger.deposit("buyer", "USD", 500_000L, 1L);
            ledger.deposit("seller", "AAPL", 100L, 2L);

            Trade trade = new Trade(1L, "AAPL", 10L, 20L, "buyer", "seller", 15_000L, 20L, OrderSide.BUY, 3L);
            List<LedgerEntry> entries = ledger.settleTrade(trade, "USD");

            assertEquals(4, entries.size());
            assertEquals(200_000L, ledger.balanceOf("buyer", "USD"));
            assertEquals(300_000L, ledger.balanceOf("seller", "USD"));
            assertEquals(20L, ledger.balanceOf("buyer", "AAPL"));
            assertEquals(80L, ledger.balanceOf("seller", "AAPL"));
            assertEquals(-500_000L, ledger.balanceOf(DoubleEntryLedger.TREASURY_ACCOUNT, "USD"));
            assertEquals(-100L, ledger.balanceOf(DoubleEntryLedger.TREASURY_ACCOUNT, "AAPL"));
            assertEquals(Map.of("AAPL", 20L, "USD", 200_000L), ledger.balancesForAccount("buyer"));
            assertEquals(entries, ledger.entriesForTrade(1L));

            LedgerInvariantReport report = ledger.verifyInvariants();
            assertTrue(report.valid());
            assertEquals(8L, report.totalEntries());
            assertEquals(1L, report.totalTradesSettled());
            assertEquals(Map.of("AAPL", 0L, "USD", 0L), report.netAssetDeltas());
            assertEquals(Map.of("AAPL", 100L, "USD", 500_000L), report.totalUserSupplyByAsset());
        }
    }

    @Test
    void rejectsDuplicateTradeIdAndLeavesStateUnchangedOnOverflow() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger()) {
            ledger.deposit("buyer", "USD", 100_000L, 1L);
            ledger.deposit("seller", "AAPL", 50L, 2L);

            Trade trade = new Trade(42L, "AAPL", 1L, 2L, "buyer", "seller", 1_000L, 10L, OrderSide.BUY, 3L);
            ledger.settleTrade(trade, "USD");
            assertThrows(IllegalStateException.class, () -> ledger.settleTrade(trade, "USD"));

            long entriesBefore = ledger.entryCount();
            long buyerUsdBefore = ledger.balanceOf("buyer", "USD");

            Trade overflowing = new Trade(
                    43L, "AAPL", 3L, 4L, "buyer", "seller",
                    Long.MAX_VALUE, 2L, OrderSide.SELL, 4L
            );
            assertThrows(ArithmeticException.class, () -> ledger.settleTrade(overflowing, "USD"));
            assertEquals(entriesBefore, ledger.entryCount());
            assertEquals(buyerUsdBefore, ledger.balanceOf("buyer", "USD"));
            assertTrue(ledger.verifyInvariants().valid());
        }
    }

    @Test
    void deterministicInMemoryReplayReconstructsExactBalances() {
        DoubleEntryLedger original = new DoubleEntryLedger();
        original.deposit("a1", "USD", 250_000L, 10L);
        original.deposit("a2", "BTC", 50L, 11L);
        original.settleTrade(new Trade(1L, "BTC", 1L, 2L, "a1", "a2", 4_000L, 10L, OrderSide.BUY, 12L), "USD");
        original.settleTrade(new Trade(2L, "BTC", 3L, 4L, "a2", "a1", 4_100L, 3L, OrderSide.SELL, 13L), "USD");

        DoubleEntryLedger replayed = DoubleEntryLedger.replay(original.journalSnapshot());

        assertEquals(original.entryCount(), replayed.entryCount());
        assertEquals(original.settledTradeCount(), replayed.settledTradeCount());
        assertEquals(original.balancesForAccount("a1"), replayed.balancesForAccount("a1"));
        assertEquals(original.balancesForAccount("a2"), replayed.balancesForAccount("a2"));
        assertEquals(original.verifyInvariants(), replayed.verifyInvariants());
    }

    @Test
    void fileJournalPersistsAndReplaysDeterministically(@TempDir Path tempDir) {
        Path journalFile = tempDir.resolve("ledger.journal");

        Map<String, Long> expectedBuyer;
        Map<String, Long> expectedSeller;
        long expectedEntries;

        try (DoubleEntryLedger ledger = new DoubleEntryLedger(journalFile)) {
            assertEquals(journalFile, ledger.journalPath().orElseThrow());
            ledger.deposit("buyer", "USD", 1_000_000L, 1L);
            ledger.deposit("seller", "MSFT", 200L, 2L);
            ledger.settleTrade(new Trade(1L, "MSFT", 10L, 11L, "buyer", "seller", 3_000L, 50L, OrderSide.BUY, 3L), "USD");
            expectedBuyer = ledger.balancesForAccount("buyer");
            expectedSeller = ledger.balancesForAccount("seller");
            expectedEntries = ledger.entryCount();
        }

        try (DoubleEntryLedger replayed = DoubleEntryLedger.replayFromJournal(journalFile)) {
            assertEquals(expectedEntries, replayed.entryCount());
            assertEquals(1L, replayed.settledTradeCount());
            assertEquals(expectedBuyer, replayed.balancesForAccount("buyer"));
            assertEquals(expectedSeller, replayed.balancesForAccount("seller"));
            assertTrue(replayed.verifyInvariants().valid());
        }
    }

    @Test
    void rejectsMalformedJournalAndReservedTokens(@TempDir Path tempDir) throws Exception {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger()) {
            assertThrows(IllegalArgumentException.class,
                    () -> ledger.deposit("bad|acct", "USD", 100L, 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> ledger.deposit(DoubleEntryLedger.TREASURY_ACCOUNT, "USD", 100L, 1L));
            assertThrows(IllegalArgumentException.class,
                    () -> ledger.deposit("acct", "USD", 0L, 1L));
        }

        Path corrupt = tempDir.resolve("corrupt.journal");
        Files.writeString(corrupt, "1|0|a1|USD|CREDIT\n", StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> DoubleEntryLedger.replayFromJournal(corrupt));

        LedgerEntry skippedId = LedgerEntry.credit(2L, 0L, "a1", "USD", 100L, 0L);
        assertThrows(IllegalStateException.class, () -> DoubleEntryLedger.replay(List.of(skippedId)));
    }

    @Test
    void concurrentSettlementsPreserveAllInvariants() throws Exception {
        int threads = 8;
        int tradesPerThread = 250;
        AtomicLong tradeIds = new AtomicLong(1L);

        try (DoubleEntryLedger ledger = new DoubleEntryLedger()) {
            ledger.deposit("buyer", "USD", 100_000_000L, 0L);
            ledger.deposit("seller", "AAPL", 100_000L, 0L);

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();

            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    for (int i = 0; i < tradesPerThread; i++) {
                        long id = tradeIds.getAndIncrement();
                        Trade trade = new Trade(id, "AAPL", id * 2, id * 2 + 1, "buyer", "seller", 1500L, 2L, OrderSide.BUY, id);
                        ledger.settleTrade(trade, "USD");
                    }
                    return null;
                }));
            }

            startGate.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
            pool.shutdownNow();

            long totalTrades = (long) threads * tradesPerThread;
            assertEquals(totalTrades, ledger.settledTradeCount());
            assertEquals(4L + totalTrades * 4L, ledger.entryCount());
            assertEquals(100_000_000L - totalTrades * 3_000L, ledger.balanceOf("buyer", "USD"));
            assertEquals(totalTrades * 3_000L, ledger.balanceOf("seller", "USD"));
            assertEquals(100_000L - totalTrades * 2L, ledger.balanceOf("seller", "AAPL"));
            assertEquals(totalTrades * 2L, ledger.balanceOf("buyer", "AAPL"));

            LedgerInvariantReport report = ledger.verifyInvariants();
            assertTrue(report.valid(), () -> "Violations: " + report.violations());
            assertEquals(Map.of("AAPL", 0L, "USD", 0L), report.netAssetDeltas());
        }
    }
}
