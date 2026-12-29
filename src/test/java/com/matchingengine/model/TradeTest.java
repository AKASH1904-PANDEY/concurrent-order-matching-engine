package com.matchingengine.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TradeTest {

    @Test
    void createsValidTradeAndComputesExactNotional() {
        Trade trade = new Trade(
                100L,
                "AAPL",
                1L,
                2L,
                "buyer-1",
                "seller-1",
                15025L,
                40L,
                OrderSide.BUY,
                9999L
        );

        assertEquals(100L, trade.tradeId());
        assertEquals("AAPL", trade.symbol());
        assertEquals(1L, trade.buyOrderId());
        assertEquals(2L, trade.sellOrderId());
        assertEquals("buyer-1", trade.buyerAccountId());
        assertEquals("seller-1", trade.sellerAccountId());
        assertEquals(15025L, trade.priceTicks());
        assertEquals(40L, trade.quantity());
        assertEquals(OrderSide.BUY, trade.aggressorSide());
        assertEquals(9999L, trade.timestampNanos());
        assertEquals(601_000L, trade.notionalTicks());
    }

    @Test
    void notionalTicksDetectsArithmeticOverflow() {
        Trade huge = new Trade(
                1L, "BTC", 1L, 2L, "b", "s",
                Long.MAX_VALUE, 2L, OrderSide.SELL, 1L
        );
        assertThrows(ArithmeticException.class, huge::notionalTicks);
    }

    @Test
    void rejectsInvalidConstructorArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(0L, "AAPL", 1L, 2L, "b", "s", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, " ", 1L, 2L, "b", "s", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 0L, 2L, "b", "s", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 1L, 0L, "b", "s", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 5L, 5L, "b", "s", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 1L, 2L, null, "s", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 1L, 2L, "b", "", 100L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 1L, 2L, "b", "s", 0L, 1L, OrderSide.BUY, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 1L, 2L, "b", "s", 100L, -1L, OrderSide.BUY, 0L));
        assertThrows(NullPointerException.class,
                () -> new Trade(1L, "AAPL", 1L, 2L, "b", "s", 100L, 1L, null, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new Trade(1L, "AAPL", 1L, 2L, "b", "s", 100L, 1L, OrderSide.BUY, -5L));
    }
}
