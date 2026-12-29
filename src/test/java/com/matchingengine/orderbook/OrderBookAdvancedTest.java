package com.matchingengine.orderbook;

import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.OrderStatus;
import com.matchingengine.model.SelfTradePreventionPolicy;
import com.matchingengine.model.TimeInForce;
import com.matchingengine.orderbook.OrderBookSnapshot.PriceLevelSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderBookAdvancedTest {

    private static final String SYMBOL = "AAPL";

    @Test
    void iocLimitOrderMatchesAvailableLiquidityAndCancelsRemainder() {
        OrderBook book = new OrderBook(SYMBOL);
        book.submit(Order.limit(1L, "s1", SYMBOL, OrderSide.SELL, 1000L, 6L, 1L, 10L));

        Order iocBuy = Order.limit(2L, "b1", SYMBOL, OrderSide.BUY, 1000L, 15L, 2L, 11L, TimeInForce.IOC);
        MatchResult result = book.submit(iocBuy);

        assertEquals(1, result.trades().size());
        assertEquals(6L, result.totalFilledQuantity());
        assertEquals(9L, result.finalOrder().remainingQuantity());
        assertEquals(OrderStatus.CANCELLED, result.finalOrder().status());
        assertFalse(result.isRestingOnBook());
        assertEquals(0, book.orderCount());
    }

    @Test
    void fokLimitAndMarketOrdersFillCompletelyOrCancelAtomically() {
        OrderBook book = new OrderBook(SYMBOL);
        book.submit(Order.limit(1L, "s1", SYMBOL, OrderSide.SELL, 1000L, 4L, 1L, 10L));
        book.submit(Order.limit(2L, "s2", SYMBOL, OrderSide.SELL, 1010L, 5L, 2L, 11L));

        // Needs 10 @ <= 1010, only 9 available -> cancelled without touching the book.
        MatchResult failedLimit = book.submit(
                Order.limit(3L, "b1", SYMBOL, OrderSide.BUY, 1010L, 10L, 3L, 12L, TimeInForce.FOK));
        assertTrue(failedLimit.trades().isEmpty());
        assertEquals(OrderStatus.CANCELLED, failedLimit.finalOrder().status());
        assertEquals(10L, failedLimit.finalOrder().remainingQuantity());
        assertEquals(2, book.orderCount());

        // Market FOK needing 10 when only 9 available -> also cancelled atomically.
        MatchResult failedMarket = book.submit(
                Order.market(4L, "b2", SYMBOL, OrderSide.BUY, 10L, 4L, 13L, TimeInForce.FOK));
        assertTrue(failedMarket.trades().isEmpty());
        assertEquals(OrderStatus.CANCELLED, failedMarket.finalOrder().status());
        assertEquals(2, book.orderCount());

        // Needs 9 @ <= 1010 -> fills completely across both levels.
        MatchResult filled = book.submit(
                Order.limit(5L, "b3", SYMBOL, OrderSide.BUY, 1010L, 9L, 5L, 14L, TimeInForce.FOK));
        assertEquals(2, filled.trades().size());
        assertEquals(OrderStatus.FILLED, filled.finalOrder().status());
        assertEquals(0, book.orderCount());
    }

    @Test
    void selfTradePreventionCancelRestingContinuesToNextMaker() {
        OrderBook book = new OrderBook(SYMBOL, new AtomicLong(1L)::getAndIncrement,
                SelfTradePreventionPolicy.CANCEL_RESTING);

        book.submit(Order.limit(1L, "mm", SYMBOL, OrderSide.SELL, 1000L, 5L, 1L, 10L));
        book.submit(Order.limit(2L, "other", SYMBOL, OrderSide.SELL, 1000L, 8L, 2L, 11L));

        MatchResult result = book.submit(Order.limit(3L, "mm", SYMBOL, OrderSide.BUY, 1000L, 6L, 3L, 12L));

        assertEquals(1, result.trades().size());
        assertEquals(2L, result.trades().get(0).sellOrderId());
        assertEquals(6L, result.trades().get(0).quantity());
        assertEquals(1, result.cancelledMakerOrders().size());
        assertEquals(1L, result.cancelledMakerOrders().get(0).orderId());
        assertEquals(OrderStatus.CANCELLED, result.cancelledMakerOrders().get(0).status());
        assertEquals(OrderStatus.FILLED, result.finalOrder().status());
        assertTrue(book.getOrder(1L).isEmpty());
        assertEquals(2L, book.getOrder(2L).orElseThrow().remainingQuantity());
    }

    @Test
    void selfTradePreventionCancelIncomingPreservesRestingOrder() {
        OrderBook book = new OrderBook(SYMBOL, new AtomicLong(1L)::getAndIncrement,
                SelfTradePreventionPolicy.CANCEL_INCOMING);

        book.submit(Order.limit(1L, "mm", SYMBOL, OrderSide.SELL, 1000L, 5L, 1L, 10L));
        MatchResult result = book.submit(Order.limit(2L, "mm", SYMBOL, OrderSide.BUY, 1000L, 5L, 2L, 11L));

        assertTrue(result.trades().isEmpty());
        assertTrue(result.cancelledMakerOrders().isEmpty());
        assertEquals(OrderStatus.CANCELLED, result.finalOrder().status());
        assertEquals(1, book.orderCount());
        assertEquals(5L, book.getOrder(1L).orElseThrow().remainingQuantity());
    }

    @Test
    void selfTradePreventionCancelBothCancelsMakerAndTakerRemainder() {
        OrderBook book = new OrderBook(SYMBOL, new AtomicLong(1L)::getAndIncrement,
                SelfTradePreventionPolicy.CANCEL_BOTH);

        book.submit(Order.limit(1L, "mm", SYMBOL, OrderSide.SELL, 1000L, 5L, 1L, 10L));
        book.submit(Order.limit(2L, "other", SYMBOL, OrderSide.SELL, 1000L, 5L, 2L, 11L));

        MatchResult result = book.submit(Order.limit(3L, "mm", SYMBOL, OrderSide.BUY, 1000L, 10L, 3L, 12L));

        assertTrue(result.trades().isEmpty());
        assertEquals(OrderStatus.CANCELLED, result.finalOrder().status());
        assertEquals(1, result.cancelledMakerOrders().size());
        assertEquals(1L, result.cancelledMakerOrders().get(0).orderId());
        assertTrue(book.getOrder(1L).isEmpty());
        assertEquals(5L, book.getOrder(2L).orElseThrow().remainingQuantity());
    }

    @Test
    void fokRespectsSelfTradePreventionWithoutMutatingRestingOrders() {
        OrderBook cancelRestingBook = new OrderBook(SYMBOL, new AtomicLong(1L)::getAndIncrement,
                SelfTradePreventionPolicy.CANCEL_RESTING);
        cancelRestingBook.submit(Order.limit(1L, "mm", SYMBOL, OrderSide.SELL, 1000L, 10L, 1L, 10L));
        cancelRestingBook.submit(Order.limit(2L, "other", SYMBOL, OrderSide.SELL, 1000L, 5L, 2L, 11L));

        // Only 5 non-self shares available -> FOK fails without cancelling resting order 1.
        MatchResult fokFailed = cancelRestingBook.submit(
                Order.limit(3L, "mm", SYMBOL, OrderSide.BUY, 1000L, 10L, 3L, 12L, TimeInForce.FOK));
        assertTrue(fokFailed.trades().isEmpty());
        assertEquals(OrderStatus.CANCELLED, fokFailed.finalOrder().status());
        assertTrue(fokFailed.cancelledMakerOrders().isEmpty());
        assertEquals(2, cancelRestingBook.orderCount());

        // 5 non-self shares available -> FOK skips order 1 (cancelling it) and fills order 2 completely.
        MatchResult fokSucceeded = cancelRestingBook.submit(
                Order.limit(4L, "mm", SYMBOL, OrderSide.BUY, 1000L, 5L, 4L, 13L, TimeInForce.FOK));
        assertEquals(1, fokSucceeded.trades().size());
        assertEquals(2L, fokSucceeded.trades().get(0).sellOrderId());
        assertEquals(1, fokSucceeded.cancelledMakerOrders().size());
        assertEquals(OrderStatus.FILLED, fokSucceeded.finalOrder().status());
        assertEquals(0, cancelRestingBook.orderCount());
    }

    @Test
    void amendSizeReductionPreservesPriorityWhileIncreaseOrPriceChangeLosesPriority() {
        OrderBook book = new OrderBook(SYMBOL);

        book.submit(Order.limit(1L, "s1", SYMBOL, OrderSide.SELL, 1000L, 10L, 1L, 10L));
        book.submit(Order.limit(2L, "s2", SYMBOL, OrderSide.SELL, 1000L, 10L, 2L, 11L));

        // Size reduction at same price: order 1 drops 10 -> 4, KEEPS head priority.
        MatchResult reduced = book.amend(1L, 1000L, 4L, 3L, 12L).orElseThrow();
        assertEquals(4L, reduced.finalOrder().remainingQuantity());
        assertEquals(1L, reduced.finalOrder().sequenceNumber());
        assertEquals(List.of(new PriceLevelSnapshot(1000L, 14L, 2)), book.snapshot().asks());

        // No-op amend returns existing order unchanged.
        MatchResult noop = book.amend(1L, 1000L, 4L, 4L, 13L).orElseThrow();
        assertEquals(4L, noop.finalOrder().remainingQuantity());
        assertEquals(1L, noop.finalOrder().sequenceNumber());

        // Size increase at same price: order 1 grows 4 -> 8, LOSES head priority behind order 2.
        MatchResult increased = book.amend(1L, 1000L, 8L, 5L, 14L).orElseThrow();
        assertEquals(8L, increased.finalOrder().remainingQuantity());
        assertEquals(5L, increased.finalOrder().sequenceNumber());
        assertEquals(List.of(new PriceLevelSnapshot(1000L, 18L, 2)), book.snapshot().asks());

        // Buying 10 must now fill order 2 completely before touching order 1.
        MatchResult match = book.submit(Order.limit(3L, "b1", SYMBOL, OrderSide.BUY, 1000L, 10L, 6L, 15L));
        assertEquals(1, match.trades().size());
        assertEquals(2L, match.trades().get(0).sellOrderId());

        // Price change that crosses resting bid executes immediately.
        book.submit(Order.limit(4L, "b2", SYMBOL, OrderSide.BUY, 990L, 5L, 7L, 16L));
        MatchResult crossedAmend = book.amend(1L, 990L, 8L, 8L, 17L).orElseThrow();
        assertEquals(1, crossedAmend.trades().size());
        assertEquals(990L, crossedAmend.trades().get(0).priceTicks());
        assertEquals(5L, crossedAmend.trades().get(0).quantity());
        assertEquals(3L, crossedAmend.finalOrder().remainingQuantity());
        assertEquals(990L, book.bestAsk().orElseThrow());

        // Unknown order returns empty; invalid args rejected.
        assertEquals(Optional.empty(), book.amend(999L, 1000L, 5L, 9L, 18L));
        assertThrows(IllegalArgumentException.class, () -> book.amend(1L, 0L, 5L, 9L, 18L));
        assertThrows(IllegalArgumentException.class, () -> book.amend(1L, 1000L, 0L, 9L, 18L));
    }

    @Test
    void rejectsMarketOrderWithGtcTimeInForce() {
        assertThrows(IllegalArgumentException.class,
                () -> Order.market(1L, "a", SYMBOL, OrderSide.BUY, 10L, 1L, 1L, TimeInForce.GTC));
    }
}
