package com.matchingengine.model;

/**
 * Policy applied when an incoming order would match against a resting order from the same account.
 */
public enum SelfTradePreventionPolicy {
    /**
     * Allows self-trades to execute normally.
     */
    NONE,

    /**
     * Cancels the resting (maker) order and continues matching against subsequent orders.
     */
    CANCEL_RESTING,

    /**
     * Cancels the remaining quantity of the incoming (taker) order without touching the resting order.
     */
    CANCEL_INCOMING,

    /**
     * Cancels both the resting (maker) order and the remaining quantity of the incoming (taker) order.
     */
    CANCEL_BOTH
}
