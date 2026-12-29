package com.matchingengine.engine;

import com.matchingengine.ledger.DoubleEntryLedger;
import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.OrderStatus;
import com.matchingengine.model.SelfTradePreventionPolicy;
import com.matchingengine.model.TimeInForce;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MatchingEngineAdvancedTest {

    @Test
    void stpCancelRestingUpdatesHistoryIndexAndCancelCounter() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(
                     ledger, "USD", 8, 2, SelfTradePreventionPolicy.CANCEL_RESTING)) {

            assertEquals(SelfTradePreventionPolicy.CANCEL_RESTING, engine.selfTradePreventionPolicy());
            ledger.deposit("mm", "USD", 500_000L, 0L);
            ledger.deposit("other", "AAPL", 100L, 0L);

            ExecutionReport selfAsk = engine.submitLimitOrder("mm", "AAPL", OrderSide.SELL, 10_000L, 5L);
            ExecutionReport otherAsk = engine.submitLimitOrder("other", "AAPL", OrderSide.SELL, 10_000L, 10L);

            ExecutionReport buy = engine.submitLimitOrder("mm", "AAPL", OrderSide.BUY, 10_000L, 6L);
            assertEquals(1, buy.trades().size());
            assertEquals(otherAsk.finalOrder().orderId(), buy.trades().get(0).sellOrderId());
            assertEquals(OrderStatus.FILLED, buy.finalOrder().status());

            Order cancelledSelf = engine.getOrder(selfAsk.finalOrder().orderId()).orElseThrow();
            assertEquals(OrderStatus.CANCELLED, cancelledSelf.status());
            assertTrue(engine.cancelOrder(selfAsk.finalOrder().orderId()).isEmpty());
            assertEquals(1L, engine.totalCancelledOrders());
            assertEquals(1L, engine.totalTradesExecuted());
            assertTrue(ledger.verifyInvariants().valid());
        }
    }

    @Test
    void supportsIocFokAndRejectsMarketGtc() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger)) {

            engine.submitLimitOrder("seller", "AAPL", OrderSide.SELL, 10_000L, 5L);

            assertThrows(IllegalArgumentException.class,
                    () -> engine.submitMarketOrder("buyer", "AAPL", OrderSide.BUY, 5L, TimeInForce.GTC));

            ExecutionReport failedFok = engine.submitLimitOrder(
                    "buyer", "AAPL", OrderSide.BUY, 10_000L, 8L, TimeInForce.FOK);
            assertEquals(OrderStatus.CANCELLED, failedFok.finalOrder().status());
            assertTrue(failedFok.trades().isEmpty());

            ExecutionReport partialIoc = engine.submitLimitOrder(
                    "buyer", "AAPL", OrderSide.BUY, 10_000L, 8L, TimeInForce.IOC);
            assertEquals(OrderStatus.CANCELLED, partialIoc.finalOrder().status());
            assertEquals(1, partialIoc.trades().size());
            assertEquals(5L, partialIoc.trades().get(0).quantity());
            assertEquals(0, engine.snapshot("AAPL").orElseThrow().totalOrderCount());
            assertTrue(ledger.verifyInvariants().valid());
        }
    }

    @Test
    void amendOrderSettlesCrossingTradesAndRemovesFilledOrderFromIndex() {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger)) {

            ledger.deposit("buyer", "USD", 500_000L, 0L);
            ledger.deposit("seller", "AAPL", 50L, 0L);

            ExecutionReport ask = engine.submitLimitOrder("seller", "AAPL", OrderSide.SELL, 10_500L, 10L);
            ExecutionReport bid = engine.submitLimitOrder("buyer", "AAPL", OrderSide.BUY, 10_000L, 10L);

            // Size down bid -> stays resting with 6 remaining.
            ExecutionReport reduced = engine.amendOrder(bid.finalOrder().orderId(), 10_000L, 6L).orElseThrow();
            assertEquals(6L, reduced.finalOrder().remainingQuantity());
            assertEquals(OrderStatus.NEW, reduced.finalOrder().status());

            // Amend bid price up to cross ask -> fills completely & settles ledger.
            ExecutionReport crossed = engine.amendOrder(bid.finalOrder().orderId(), 10_500L, 6L).orElseThrow();
            assertEquals(1, crossed.trades().size());
            assertEquals(4, crossed.ledgerEntries().size());
            assertEquals(OrderStatus.FILLED, crossed.finalOrder().status());
            assertTrue(engine.amendOrder(bid.finalOrder().orderId(), 10_600L, 6L).isEmpty());
            assertTrue(engine.cancelOrder(bid.finalOrder().orderId()).isEmpty());

            Order askAfter = engine.getOrder(ask.finalOrder().orderId()).orElseThrow();
            assertEquals(OrderStatus.PARTIALLY_FILLED, askAfter.status());
            assertEquals(4L, askAfter.remainingQuantity());
            assertEquals(6L, ledger.balanceOf("buyer", "AAPL"));
            assertTrue(ledger.verifyInvariants().valid());
        }
    }

    @Test
    @Timeout(15)
    void concurrentAmendAndFillRaceNeverCorruptsLedger() throws Exception {
        try (DoubleEntryLedger ledger = new DoubleEntryLedger();
             MatchingEngine engine = new MatchingEngine(ledger, "USD", 8, 4)) {

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < 100; i++) {
                    ExecutionReport resting = engine.submitLimitOrder("seller", "AAPL", OrderSide.SELL, 10_000L, 10L);
                    long orderId = resting.finalOrder().orderId();
                    CountDownLatch gate = new CountDownLatch(1);

                    Future<Optional<ExecutionReport>> amend = pool.submit(() -> {
                        gate.await();
                        return engine.amendOrder(orderId, 10_000L, 5L);
                    });
                    Future<ExecutionReport> aggressor = pool.submit(() -> {
                        gate.await();
                        return engine.submitMarketOrder("buyer", "AAPL", OrderSide.BUY, 10L);
                    });

                    gate.countDown();
                    amend.get(5, TimeUnit.SECONDS);
                    aggressor.get(5, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            assertTrue(ledger.verifyInvariants().valid());
            assertEquals(ledger.settledTradeCount(), engine.totalTradesExecuted());
        }
    }
}
