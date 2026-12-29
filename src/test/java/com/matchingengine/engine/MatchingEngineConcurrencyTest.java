package com.matchingengine.engine;

import com.matchingengine.ledger.DoubleEntryLedger;
import com.matchingengine.ledger.LedgerInvariantReport;
import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.OrderStatus;
import com.matchingengine.model.Trade;
import com.matchingengine.orderbook.OrderBookSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchingEngineConcurrencyTest {

    @Test
    void matchesSettlesAndTracksOrderLifecycleEndToEnd() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger)) {

            ledger.deposit("buyer-1", "USD", 1_000_000L, 0L);
            ledger.deposit("seller-1", "AAPL", 100L, 0L);

            ExecutionReport restingAsk = engine.submitLimitOrder("seller-1", "AAPL", OrderSide.SELL, 15_000L, 25L);
            assertTrue(restingAsk.trades().isEmpty());
            assertEquals(OrderStatus.NEW, restingAsk.finalOrder().status());

            ExecutionReport incomingBuy = engine.submitLimitOrder("buyer-1", "AAPL", OrderSide.BUY, 15_500L, 10L);
            assertEquals(1, incomingBuy.trades().size());
            assertEquals(4, incomingBuy.ledgerEntries().size());
            assertEquals(OrderStatus.FILLED, incomingBuy.finalOrder().status());
            assertEquals(15_000L, incomingBuy.trades().get(0).priceTicks());
            assertTrue(incomingBuy.latencyNanos() >= 0L);

            Order makerAfterPartial = engine.getOrder(restingAsk.finalOrder().orderId()).orElseThrow();
            assertEquals(OrderStatus.PARTIALLY_FILLED, makerAfterPartial.status());
            assertEquals(15L, makerAfterPartial.remainingQuantity());

            OrderBookSnapshot snapshot = engine.snapshot("AAPL").orElseThrow();
            assertEquals(15_000L, snapshot.bestAsk().orElseThrow());
            assertEquals(15L, snapshot.asks().get(0).totalQuantity());

            Optional<Order> cancelled = engine.cancelOrder(restingAsk.finalOrder().orderId());
            assertTrue(cancelled.isPresent());
            assertEquals(OrderStatus.CANCELLED, cancelled.get().status());
            assertEquals(15L, cancelled.get().remainingQuantity());
            assertTrue(engine.cancelOrder(restingAsk.finalOrder().orderId()).isEmpty());

            assertEquals(850_000L, ledger.balanceOf("buyer-1", "USD"));
            assertEquals(150_000L, ledger.balanceOf("seller-1", "USD"));
            assertEquals(10L, ledger.balanceOf("buyer-1", "AAPL"));
            assertEquals(90L, ledger.balanceOf("seller-1", "AAPL"));
            assertEquals(2L, engine.totalOrdersProcessed());
            assertEquals(1L, engine.totalTradesExecuted());
            assertEquals(1L, engine.totalCancelledOrders());
            assertTrue(ledger.verifyInvariants().valid());
        }
    }

    @Test
    @Timeout(30)
    void highContentionMultiSymbolStressTestPreservesConservationOfFunds() throws Exception {
        String[] symbols = {"AAPL", "MSFT", "GOOG", "BTC"};
        int numAccounts = 12;
        int workerThreads = 8;
        int ordersPerThread = 750;
        long initialCashPerAccount = 50_000_000L;
        long initialAssetPerAccount = 10_000L;

        Map<String, Long> expectedSupply = new HashMap<>();
        expectedSupply.put("USD", initialCashPerAccount * numAccounts);
        for (String symbol : symbols) {
            expectedSupply.put(symbol, initialAssetPerAccount * numAccounts);
        }

        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger, "USD", 16, 4)) {

            for (int a = 0; a < numAccounts; a++) {
                String account = "acct-" + a;
                ledger.deposit(account, "USD", initialCashPerAccount, 0L);
                for (String symbol : symbols) {
                    ledger.deposit(account, symbol, initialAssetPerAccount, 0L);
                }
            }

            Set<Long> seenTradeIds = ConcurrentHashMap.newKeySet();
            ConcurrentLinkedQueue<Long> restingOrderIds = new ConcurrentLinkedQueue<>();
            AtomicInteger duplicateTrades = new AtomicInteger(0);
            AtomicInteger observedTrades = new AtomicInteger(0);

            ExecutorService callers = Executors.newFixedThreadPool(workerThreads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();

            for (int t = 0; t < workerThreads; t++) {
                int seed = 1000 + t * 37;
                futures.add(callers.submit(() -> {
                    Random random = new Random(seed);
                    startGate.await();

                    for (int i = 0; i < ordersPerThread; i++) {
                        String account = "acct-" + random.nextInt(numAccounts);
                        String symbol = symbols[random.nextInt(symbols.length)];
                        OrderSide side = random.nextBoolean() ? OrderSide.BUY : OrderSide.SELL;
                        long qty = 1L + random.nextInt(20);

                        ExecutionReport report;
                        if (random.nextInt(10) == 0) {
                            report = engine.submitMarketOrder(account, symbol, side, qty);
                        } else {
                            long priceTicks = 9_950L + random.nextInt(101);
                            report = engine.submitLimitOrder(account, symbol, side, priceTicks, qty);
                        }

                        assertTrue(report.latencyNanos() >= 0L);
                        for (Trade trade : report.trades()) {
                            observedTrades.incrementAndGet();
                            if (!seenTradeIds.add(trade.tradeId())) {
                                duplicateTrades.incrementAndGet();
                            }
                        }

                        if (report.finalOrder().isActive()) {
                            restingOrderIds.add(report.finalOrder().orderId());
                        }

                        if (i % 5 == 0) {
                            Long toCancel = restingOrderIds.poll();
                            if (toCancel != null) {
                                engine.cancelOrder(toCancel);
                            }
                        }

                        if (i % 25 == 0) {
                            engine.snapshot(symbol, 5);
                        }
                    }
                    return null;
                }));
            }

            startGate.countDown();
            for (Future<?> future : futures) {
                future.get(25, TimeUnit.SECONDS);
            }
            callers.shutdownNow();

            long totalSubmitted = (long) workerThreads * ordersPerThread;
            assertEquals(totalSubmitted, engine.totalOrdersProcessed());
            assertEquals(0, duplicateTrades.get(), "Detected duplicate tradeId under concurrency");
            assertEquals(observedTrades.get(), engine.totalTradesExecuted());
            assertEquals(observedTrades.get(), ledger.settledTradeCount());
            assertTrue(observedTrades.get() > 0, "Expected trades to execute during stress test");

            LedgerInvariantReport report = ledger.verifyInvariants();
            assertTrue(report.valid(), () -> "Ledger invariant violations: " + report.violations());
            assertEquals(expectedSupply, report.totalUserSupplyByAsset());
            for (Long netDelta : report.netAssetDeltas().values()) {
                assertEquals(0L, netDelta);
            }

            // Deterministic replay must produce identical balances for every account.
            DoubleEntryLedger replayed = DoubleEntryLedger.replay(ledger.journalSnapshot());
            assertEquals(ledger.entryCount(), replayed.entryCount());
            assertEquals(ledger.settledTradeCount(), replayed.settledTradeCount());
            for (int a = 0; a < numAccounts; a++) {
                String account = "acct-" + a;
                assertEquals(ledger.balancesForAccount(account), replayed.balancesForAccount(account));
            }
        }
    }

    @Test
    @Timeout(20)
    void concurrentCancelAndFillRaceNeverDoubleCancelsOrCorruptsState() throws Exception {
        int rounds = 200;

        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger, "USD", 8, 4)) {

            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                for (int i = 0; i < rounds; i++) {
                    ExecutionReport resting = engine.submitLimitOrder("seller", "AAPL", OrderSide.SELL, 10_000L, 10L);
                    long orderId = resting.finalOrder().orderId();

                    CountDownLatch gate = new CountDownLatch(1);
                    Future<Optional<Order>> cancelA = pool.submit(() -> {
                        gate.await();
                        return engine.cancelOrder(orderId);
                    });
                    Future<Optional<Order>> cancelB = pool.submit(() -> {
                        gate.await();
                        return engine.cancelOrder(orderId);
                    });
                    Future<ExecutionReport> aggressor = pool.submit(() -> {
                        gate.await();
                        return engine.submitMarketOrder("buyer", "AAPL", OrderSide.BUY, 10L);
                    });

                    gate.countDown();
                    boolean aCancelled = cancelA.get(5, TimeUnit.SECONDS).isPresent();
                    boolean bCancelled = cancelB.get(5, TimeUnit.SECONDS).isPresent();
                    ExecutionReport buyReport = aggressor.get(5, TimeUnit.SECONDS);

                    assertFalse(aCancelled && bCancelled, "Order was cancelled twice in round " + i);
                    boolean filled = buyReport.finalOrder().isFilled();
                    assertTrue((aCancelled || bCancelled) ^ filled,
                            "Order must be either cancelled or filled, never both or neither");
                }
            } finally {
                pool.shutdownNow();
            }

            assertTrue(ledger.verifyInvariants().valid());
            long totalTrades = engine.totalTradesExecuted();
            assertEquals(totalTrades + engine.totalCancelledOrders(), rounds);
        }
    }

    @Test
    @Timeout(15)
    void asyncSubmissionViaExecutorServiceCompletesCleanly() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger, "USD", 16, 4)) {

            List<CompletableFuture<ExecutionReport>> asks = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                asks.add(engine.submitLimitOrderAsync("seller", "AAPL", OrderSide.SELL, 10_000L, 5L));
            }
            CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).join();

            List<CompletableFuture<ExecutionReport>> buys = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                buys.add(engine.submitMarketOrderAsync("buyer", "AAPL", OrderSide.BUY, 5L));
            }
            CompletableFuture.allOf(buys.toArray(CompletableFuture[]::new)).join();

            assertEquals(100L, engine.totalOrdersProcessed());
            assertEquals(50L, engine.totalTradesExecuted());
            assertEquals(250L, ledger.balanceOf("buyer", "AAPL"));
            assertEquals(-250L, ledger.balanceOf("seller", "AAPL"));
            assertEquals(-2_500_000L, ledger.balanceOf("buyer", "USD"));
            assertEquals(2_500_000L, ledger.balanceOf("seller", "USD"));
            assertTrue(ledger.verifyInvariants().valid());
        }
    }

    @Test
    void rejectsInvalidConfigurationAndSubmissions() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger()) {
            assertThrows(IllegalArgumentException.class,
                    () -> new MatchingEngine(ledger, "USD", 3, 2));
            assertThrows(IllegalArgumentException.class,
                    () -> new MatchingEngine(ledger, " ", 4, 2));
            assertThrows(IllegalArgumentException.class,
                    () -> new MatchingEngine(ledger, "USD", 4, 0));

            try (MatchingEngine engine = new MatchingEngine(ledger)) {
                assertThrows(IllegalArgumentException.class,
                        () -> engine.submitLimitOrder("a", "USD", OrderSide.BUY, 100L, 1L));
                assertThrows(IllegalArgumentException.class,
                        () -> engine.submitLimitOrder("a", "AAPL", OrderSide.BUY, 0L, 1L));
                assertThrows(IllegalArgumentException.class,
                        () -> engine.submitMarketOrder("a", "AAPL", OrderSide.SELL, 0L));
                assertThrows(IllegalArgumentException.class,
                        () -> engine.snapshot("AAPL", 0));
                assertTrue(engine.snapshot("UNKNOWN").isEmpty());
                assertTrue(engine.cancelOrder(999L).isEmpty());
            }
        }
    }
}
