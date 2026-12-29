package com.matchingengine.model;

/**
 * Execution lifetime policy controlling how unfilled order quantity is handled.
 */
public enum TimeInForce {
    /**
     * Good-Til-Cancelled: unfilled remainder rests on the order book until filled or cancelled.
     */
    GTC,

    /**
     * Immediate-or-Cancel: executes any immediately available quantity and cancels the remainder.
     */
    IOC,

    /**
     * Fill-or-Kill: executes only if the entire quantity can be filled immediately; otherwise cancels atomically.
     */
    FOK
}
