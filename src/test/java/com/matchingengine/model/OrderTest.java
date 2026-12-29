package com.matchingengine.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderTest {

    @Test
    void createsValidLimitOrder() {
        Order order = Order.limit(1L, "acct-1", "AAPL", OrderSide.BUY, 15025L, 100L, 1L, 1000L);

        assertEquals(1L, order.orderId());
        assertEquals("acct-1", order.accountId());
        assertEquals("AAPL", order.symbol());
        assertEquals(OrderSide.BUY, order.side());
        assertEquals(OrderType.LIMIT, order.type());
        assertEquals(15025L, order.priceTicks());
        assertEquals(100L, order.quantity());
        assertEquals(100L, order.remainingQuantity());
        assertEquals(0L, order.filledQuantity());
        assertEquals(OrderStatus.NEW, order.status());
        assertEquals(1L, order.sequenceNumber());
        assertEquals(1000L, order.timestampNanos());
        assertTrue(order.isActive());
        assertFalse(order.isFilled());
    }

    @Test
    void createsValidMarketOrder() {
        Order order = Order.market(2L, "acct-2", "AAPL", OrderSide.SELL, 50L, 2L, 2000L);

        assertEquals(OrderType.MARKET, order.type());
        assertEquals(0L, order.priceTicks());
        assertEquals(50L, order.remainingQuantity());
        assertEquals(OrderStatus.NEW, order.status());
    }

    @Test
    void withFillProducesImmutablePartialAndFullTransitions() {
        Order initial = Order.limit(10L, "acct-1", "BTC", OrderSide.BUY, 6000000L, 10L, 1L, 500L);

        Order partial = initial.withFill(4L);
        assertNotSame(initial, partial);
        assertEquals(OrderStatus.NEW, initial.status());
        assertEquals(10L, initial.remainingQuantity());

        assertEquals(OrderStatus.PARTIALLY_FILLED, partial.status());
        assertEquals(6L, partial.remainingQuantity());
        assertEquals(4L, partial.filledQuantity());
        assertTrue(partial.isActive());
        assertFalse(partial.isFilled());

        Order filled = partial.withFill(6L);
        assertEquals(OrderStatus.FILLED, filled.status());
        assertEquals(0L, filled.remainingQuantity());
        assertEquals(10L, filled.filledQuantity());
        assertFalse(filled.isActive());
        assertTrue(filled.isFilled());
        assertTrue(filled.status().isTerminal());
    }

    @Test
    void withCancelledAndRejectedTransitionsWorkAsExpected() {
        Order fresh = Order.limit(11L, "acct-1", "AAPL", OrderSide.BUY, 1000L, 20L, 1L, 100L);
        Order rejected = fresh.withRejected();
        assertEquals(OrderStatus.REJECTED, rejected.status());
        assertEquals(20L, rejected.remainingQuantity());
        assertTrue(rejected.status().isTerminal());

        Order partial = fresh.withFill(5L);
        Order cancelled = partial.withCancelled();
        assertEquals(OrderStatus.CANCELLED, cancelled.status());
        assertEquals(15L, cancelled.remainingQuantity());
        assertTrue(cancelled.status().isTerminal());

        assertThrows(IllegalStateException.class, partial::withRejected);
        assertThrows(IllegalStateException.class, cancelled::withCancelled);
        assertThrows(IllegalStateException.class, () -> cancelled.withFill(1L));
    }

    @Test
    void rejectsInvalidFillQuantitiesAndTerminalFills() {
        Order order = Order.limit(12L, "acct-1", "AAPL", OrderSide.SELL, 1000L, 10L, 1L, 100L);

        assertThrows(IllegalArgumentException.class, () -> order.withFill(0L));
        assertThrows(IllegalArgumentException.class, () -> order.withFill(-3L));
        assertThrows(IllegalArgumentException.class, () -> order.withFill(11L));

        Order filled = order.withFill(10L);
        assertThrows(IllegalStateException.class, () -> filled.withFill(1L));
        assertThrows(IllegalStateException.class, filled::withCancelled);
    }

    @Test
    void rejectsInvalidConstructorArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(0L, "a", "AAPL", OrderSide.BUY, 100L, 10L, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(1L, "  ", "AAPL", OrderSide.BUY, 100L, 10L, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(1L, "a", "", OrderSide.BUY, 100L, 10L, 0L, 0L));
        assertThrows(NullPointerException.class,
                () -> Order.limit(1L, "a", "AAPL", null, 100L, 10L, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(1L, "a", "AAPL", OrderSide.BUY, 0L, 10L, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Order(1L, "a", "AAPL", OrderSide.BUY, OrderType.MARKET,
                        100L, 10L, 10L, OrderStatus.NEW, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(1L, "a", "AAPL", OrderSide.BUY, 100L, 0L, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Order(1L, "a", "AAPL", OrderSide.BUY, OrderType.LIMIT,
                        100L, 10L, 5L, OrderStatus.NEW, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Order(1L, "a", "AAPL", OrderSide.BUY, OrderType.LIMIT,
                        100L, 10L, 10L, OrderStatus.PARTIALLY_FILLED, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Order(1L, "a", "AAPL", OrderSide.BUY, OrderType.LIMIT,
                        100L, 10L, 1L, OrderStatus.FILLED, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Order(1L, "a", "AAPL", OrderSide.BUY, OrderType.LIMIT,
                        100L, 10L, 0L, OrderStatus.CANCELLED, 0L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(1L, "a", "AAPL", OrderSide.BUY, 100L, 10L, -1L, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> Order.limit(1L, "a", "AAPL", OrderSide.BUY, 100L, 10L, 0L, -1L));
    }

    @Test
    void enumHelpersWorkCorrectly() {
        assertEquals(OrderSide.SELL, OrderSide.BUY.opposite());
        assertEquals(OrderSide.BUY, OrderSide.SELL.opposite());

        assertTrue(OrderStatus.NEW.isActive());
        assertTrue(OrderStatus.PARTIALLY_FILLED.isActive());
        assertFalse(OrderStatus.FILLED.isActive());
        assertFalse(OrderStatus.CANCELLED.isActive());
        assertFalse(OrderStatus.REJECTED.isActive());
    }
}
