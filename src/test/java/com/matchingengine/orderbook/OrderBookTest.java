package com.matchingengine.orderbook;

import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.OrderStatus;
import com.matchingengine.model.Trade;
import com.matchingengine.orderbook.OrderBookSnapshot.PriceLevelSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderBookTest {

    private static final String SYMBOL = "AAPL";

    @Test
    void ordersBidsDescendingAndAsksAscendingWithDepthAggregation() {
        OrderBook book = new OrderBook(SYMBOL);

        book.submit(Order.limit(1L, "b1", SYMBOL, OrderSide.BUY, 1000L, 10L, 1L, 100L));
        book.submit(Order.limit(2L, "b2", SYMBOL, OrderSide.BUY, 1020L, 20L, 2L, 101L));
        book.submit(Order.limit(3L, "b3", SYMBOL, OrderSide.BUY, 1020L, 15L, 3L, 102L));
        book.submit(Order.limit(4L, "b4", SYMBOL, OrderSide.BUY, 1010L, 5L, 4L, 103L));

        book.submit(Order.limit(5L, "s1", SYMBOL, OrderSide.SELL, 1050L, 8L, 5L, 104L));
        book.submit(Order.limit(6L, "s2", SYMBOL, OrderSide.SELL, 1030L, 12L, 6L, 105L));
        book.submit(Order.limit(7L, "s3", SYMBOL, OrderSide.SELL, 1040L, 7L, 7L, 106L));
        book.submit(Order.limit(8L, "s4", SYMBOL, OrderSide.SELL, 1030L, 3L, 8L, 107L));

        assertEquals(1020L, book.bestBid().orElseThrow());
        assertEquals(1030L, book.bestAsk().orElseThrow());
        assertEquals(10L, book.spreadTicks().orElseThrow());
        assertEquals(8, book.orderCount());
        assertEquals(3, book.bidLevelCount());
        assertEquals(3, book.askLevelCount());

        OrderBookSnapshot full = book.snapshot();
        assertEquals(List.of(
                new PriceLevelSnapshot(1020L, 35L, 2),
                new PriceLevelSnapshot(1010L, 5L, 1),
                new PriceLevelSnapshot(1000L, 10L, 1)
        ), full.bids());
        assertEquals(List.of(
                new PriceLevelSnapshot(1030L, 15L, 2),
                new PriceLevelSnapshot(1040L, 7L, 1),
                new PriceLevelSnapshot(1050L, 8L, 1)
        ), full.asks());
        assertEquals(8, full.totalOrderCount());
        assertEquals(10L, full.spreadTicks().orElseThrow());

        OrderBookSnapshot topTwo = book.snapshot(2);
        assertEquals(2, topTwo.bids().size());
        assertEquals(2, topTwo.asks().size());
        assertEquals(8, topTwo.totalOrderCount());
        assertThrows(UnsupportedOperationException.class, () -> topTwo.bids().clear());
    }

    @Test
    void enforcesStrictFifoPriorityAndPreservesHeadPositionAfterPartialFill() {
        OrderBook book = new OrderBook(SYMBOL);

        book.submit(Order.limit(1L, "seller-first", SYMBOL, OrderSide.SELL, 1000L, 10L, 1L, 10L));
        book.submit(Order.limit(2L, "seller-second", SYMBOL, OrderSide.SELL, 1000L, 10L, 2L, 11L));

        // Partially fill the head order (4 of 10).
        MatchResult firstMatch = book.submit(Order.limit(3L, "buyer-1", SYMBOL, OrderSide.BUY, 1000L, 4L, 3L, 12L));
        assertEquals(1, firstMatch.trades().size());
        Trade t1 = firstMatch.trades().get(0);
        assertEquals(1L, t1.sellOrderId());
        assertEquals(3L, t1.buyOrderId());
        assertEquals(4L, t1.quantity());
        assertEquals(OrderStatus.FILLED, firstMatch.finalOrder().status());
        assertFalse(firstMatch.isRestingOnBook());

        Order headAfterPartial = book.getOrder(1L).orElseThrow();
        assertEquals(6L, headAfterPartial.remainingQuantity());
        assertEquals(OrderStatus.PARTIALLY_FILLED, headAfterPartial.status());

        // Next buy of 8 must exhaust remaining 6 of order 1 before touching order 2.
        MatchResult secondMatch = book.submit(Order.limit(4L, "buyer-2", SYMBOL, OrderSide.BUY, 1000L, 8L, 4L, 13L));
        assertEquals(2, secondMatch.trades().size());
        assertEquals(1L, secondMatch.trades().get(0).sellOrderId());
        assertEquals(6L, secondMatch.trades().get(0).quantity());
        assertEquals(2L, secondMatch.trades().get(1).sellOrderId());
        assertEquals(2L, secondMatch.trades().get(1).quantity());

        assertTrue(book.getOrder(1L).isEmpty());
        assertEquals(8L, book.getOrder(2L).orElseThrow().remainingQuantity());
        assertEquals(1, book.orderCount());
        assertEquals(List.of(new PriceLevelSnapshot(1000L, 8L, 1)), book.snapshot().asks());
    }

    @Test
    void limitOrderSweepsMultipleLevelsAtMakerPriceAndRestsResidual() {
        OrderBook book = new OrderBook(SYMBOL);

        book.submit(Order.limit(1L, "s1", SYMBOL, OrderSide.SELL, 1000L, 5L, 1L, 10L));
        book.submit(Order.limit(2L, "s2", SYMBOL, OrderSide.SELL, 1010L, 7L, 2L, 11L));
        book.submit(Order.limit(3L, "s3", SYMBOL, OrderSide.SELL, 1050L, 10L, 3L, 12L));

        // Buy limit @ 1020 for 20 sweeps 1000 (5) and 1010 (7), rests 8 @ 1020.
        MatchResult result = book.submit(
                Order.limit(4L, "b1", SYMBOL, OrderSide.BUY, 1020L, 20L, 4L, 13L),
                999L
        );

        assertEquals(2, result.trades().size());
        assertEquals(1000L, result.trades().get(0).priceTicks());
        assertEquals(5L, result.trades().get(0).quantity());
        assertEquals(999L, result.trades().get(0).timestampNanos());
        assertEquals(OrderSide.BUY, result.trades().get(0).aggressorSide());

        assertEquals(1010L, result.trades().get(1).priceTicks());
        assertEquals(7L, result.trades().get(1).quantity());
        assertEquals(999L, result.trades().get(1).timestampNanos());

        assertEquals(OrderStatus.PARTIALLY_FILLED, result.finalOrder().status());
        assertEquals(8L, result.finalOrder().remainingQuantity());
        assertEquals(12L, result.totalFilledQuantity());
        assertTrue(result.isRestingOnBook());

        assertEquals(1020L, book.bestBid().orElseThrow());
        assertEquals(1050L, book.bestAsk().orElseThrow());
        assertEquals(30L, book.spreadTicks().orElseThrow());
        assertEquals(2, book.orderCount());
    }

    @Test
    void sellLimitOrderMatchesRestingBidsAtBidPrice() {
        OrderBook book = new OrderBook(SYMBOL);

        book.submit(Order.limit(1L, "buyer", SYMBOL, OrderSide.BUY, 1050L, 10L, 1L, 10L));
        MatchResult result = book.submit(Order.limit(2L, "seller", SYMBOL, OrderSide.SELL, 1000L, 10L, 2L, 20L));

        assertEquals(1, result.trades().size());
        Trade trade = result.trades().get(0);
        assertEquals(1L, trade.buyOrderId());
        assertEquals(2L, trade.sellOrderId());
        assertEquals("buyer", trade.buyerAccountId());
        assertEquals("seller", trade.sellerAccountId());
        assertEquals(1050L, trade.priceTicks());
        assertEquals(10L, trade.quantity());
        assertEquals(OrderSide.SELL, trade.aggressorSide());

        assertEquals(OrderStatus.FILLED, result.finalOrder().status());
        assertEquals(OrderStatus.FILLED, result.updatedMakerOrders().get(0).status());
        assertEquals(0, book.orderCount());
        assertTrue(book.bestBid().isEmpty());
        assertTrue(book.spreadTicks().isEmpty());
    }

    @Test
    void marketOrderExecutesAcrossLevelsAndCancelsUnfilledRemainder() {
        OrderBook book = new OrderBook(SYMBOL);

        // Against empty book: cancels immediately without resting.
        MatchResult emptyResult = book.submit(Order.market(1L, "b0", SYMBOL, OrderSide.BUY, 10L, 1L, 10L));
        assertTrue(emptyResult.trades().isEmpty());
        assertEquals(OrderStatus.CANCELLED, emptyResult.finalOrder().status());
        assertEquals(10L, emptyResult.finalOrder().remainingQuantity());
        assertFalse(emptyResult.isRestingOnBook());
        assertEquals(0, book.orderCount());

        // Against thin liquidity: fills what exists, cancels remainder.
        book.submit(Order.limit(2L, "s1", SYMBOL, OrderSide.SELL, 1000L, 4L, 2L, 20L));
        book.submit(Order.limit(3L, "s2", SYMBOL, OrderSide.SELL, 1020L, 3L, 3L, 21L));

        MatchResult partial = book.submit(Order.market(4L, "b1", SYMBOL, OrderSide.BUY, 15L, 4L, 22L));
        assertEquals(2, partial.trades().size());
        assertEquals(4L, partial.trades().get(0).quantity());
        assertEquals(1000L, partial.trades().get(0).priceTicks());
        assertEquals(3L, partial.trades().get(1).quantity());
        assertEquals(1020L, partial.trades().get(1).priceTicks());

        assertEquals(OrderStatus.CANCELLED, partial.finalOrder().status());
        assertEquals(7L, partial.totalFilledQuantity());
        assertEquals(8L, partial.finalOrder().remainingQuantity());
        assertFalse(partial.isRestingOnBook());
        assertEquals(0, book.orderCount());
        assertTrue(book.bestAsk().isEmpty());
    }

    @Test
    void cancelRemovesOrderPreservesFifoAndCleansEmptyPriceLevels() {
        OrderBook book = new OrderBook(SYMBOL);

        book.submit(Order.limit(1L, "b1", SYMBOL, OrderSide.BUY, 1000L, 5L, 1L, 10L));
        book.submit(Order.limit(2L, "b2", SYMBOL, OrderSide.BUY, 1000L, 6L, 2L, 11L));
        book.submit(Order.limit(3L, "b3", SYMBOL, OrderSide.BUY, 1000L, 7L, 3L, 12L));
        book.submit(Order.limit(4L, "b4", SYMBOL, OrderSide.BUY, 990L, 10L, 4L, 13L));

        // Cancel middle order (2).
        Optional<Order> cancelledMiddle = book.cancel(2L);
        assertTrue(cancelledMiddle.isPresent());
        assertEquals(OrderStatus.CANCELLED, cancelledMiddle.get().status());
        assertEquals(6L, cancelledMiddle.get().remainingQuantity());
        assertTrue(book.getOrder(2L).isEmpty());
        assertEquals(List.of(
                new PriceLevelSnapshot(1000L, 12L, 2),
                new PriceLevelSnapshot(990L, 10L, 1)
        ), book.snapshot().bids());

        // Selling 8 must match order 1 (5) then order 3 (3) — FIFO preserved.
        MatchResult match = book.submit(Order.limit(5L, "s1", SYMBOL, OrderSide.SELL, 1000L, 8L, 5L, 14L));
        assertEquals(2, match.trades().size());
        assertEquals(1L, match.trades().get(0).buyOrderId());
        assertEquals(5L, match.trades().get(0).quantity());
        assertEquals(3L, match.trades().get(1).buyOrderId());
        assertEquals(3L, match.trades().get(1).quantity());

        // Cancel partially filled order 3 (4 remaining) — level 1000 must be removed.
        Optional<Order> cancelledPartial = book.cancel(3L);
        assertTrue(cancelledPartial.isPresent());
        assertEquals(OrderStatus.CANCELLED, cancelledPartial.get().status());
        assertEquals(4L, cancelledPartial.get().remainingQuantity());
        assertEquals(990L, book.bestBid().orElseThrow());
        assertEquals(1, book.bidLevelCount());

        // Unknown or already-filled/cancelled orders return empty.
        assertTrue(book.cancel(999L).isEmpty());
        assertTrue(book.cancel(1L).isEmpty());
        assertTrue(book.cancel(2L).isEmpty());
    }

    @Test
    void usesExternalTradeIdGeneratorAcrossBooks() {
        AtomicLong globalTradeIds = new AtomicLong(100L);
        OrderBook aapl = new OrderBook("AAPL", globalTradeIds::incrementAndGet);
        OrderBook msft = new OrderBook("MSFT", globalTradeIds::incrementAndGet);

        aapl.submit(Order.limit(1L, "s", "AAPL", OrderSide.SELL, 1000L, 5L, 1L, 1L));
        Trade t1 = aapl.submit(Order.limit(2L, "b", "AAPL", OrderSide.BUY, 1000L, 5L, 2L, 2L)).trades().get(0);

        msft.submit(Order.limit(3L, "s", "MSFT", OrderSide.SELL, 2000L, 5L, 3L, 3L));
        Trade t2 = msft.submit(Order.limit(4L, "b", "MSFT", OrderSide.BUY, 2000L, 5L, 4L, 4L)).trades().get(0);

        assertEquals(101L, t1.tradeId());
        assertEquals(102L, t2.tradeId());
    }

    @Test
    void rejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> new OrderBook(" "));
        assertThrows(NullPointerException.class, () -> new OrderBook(SYMBOL, null));

        OrderBook book = new OrderBook(SYMBOL);
        Order wrongSymbol = Order.limit(1L, "a", "MSFT", OrderSide.BUY, 1000L, 5L, 1L, 1L);
        assertThrows(IllegalArgumentException.class, () -> book.submit(wrongSymbol));

        Order nonNew = Order.limit(2L, "a", SYMBOL, OrderSide.BUY, 1000L, 5L, 2L, 2L).withCancelled();
        assertThrows(IllegalArgumentException.class, () -> book.submit(nonNew));

        Order first = Order.limit(3L, "a", SYMBOL, OrderSide.BUY, 1000L, 5L, 3L, 3L);
        book.submit(first);
        assertThrows(IllegalArgumentException.class, () -> book.submit(first));

        Order fourth = Order.limit(4L, "a", SYMBOL, OrderSide.BUY, 1000L, 5L, 4L, 4L);
        assertThrows(IllegalArgumentException.class, () -> book.submit(fourth, -1L));

        assertThrows(IllegalArgumentException.class, () -> book.snapshot(0));
        assertThrows(IllegalArgumentException.class, () -> book.snapshot(-5));
    }
}
