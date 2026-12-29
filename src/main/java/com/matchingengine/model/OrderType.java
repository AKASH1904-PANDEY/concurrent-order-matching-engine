package com.matchingengine.model;

/**
 * Execution pricing type of an order.
 */
public enum OrderType {
    /**
     * Rests on the book at a specified price limit if not immediately filled.
     */
    LIMIT,

    /**
     * Executes immediately against the best available opposing liquidity.
     */
    MARKET
}
