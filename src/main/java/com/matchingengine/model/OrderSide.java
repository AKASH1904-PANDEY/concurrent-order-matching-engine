package com.matchingengine.model;

/**
 * Direction of an order in the order book.
 */
public enum OrderSide {
    BUY,
    SELL;

    /**
     * Returns the opposing side of the book.
     */
    public OrderSide opposite() {
        return this == BUY ? SELL : BUY;
    }
}
