package com.matchingengine.orderbook;

import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.OrderStatus;
import com.matchingengine.model.OrderType;
import com.matchingengine.model.Trade;
import com.matchingengine.orderbook.OrderBookSnapshot.PriceLevelSnapshot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * Single-instrument limit order book enforcing strict price-time priority.
 *
 * <p>Bids are ordered descending by price and asks are ordered ascending by price.
 * Each price level maintains a FIFO queue backed by a {@link LinkedHashMap}, enabling
 * O(1) order cancellation and in-place partial-fill updates without losing queue priority.
 *
 * <p><strong>Concurrency note:</strong> {@code OrderBook} is intentionally lock-free and
 * not thread-safe so the matching hot path incurs zero internal synchronization overhead.
 * Multi-threaded callers must serialize access per symbol (e.g., via striped locks in
 * the matching engine).
 */
public final class OrderBook {

    private final String symbol;
    private final LongSupplier tradeIdGenerator;
    private final NavigableMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    private final NavigableMap<Long, PriceLevel> asks = new TreeMap<>();
    private final Map<Long, OrderLocation> orderIndex = new HashMap<>();

    /**
     * Creates an order book for {@code symbol} with a local sequential trade ID generator.
     */
    public OrderBook(String symbol) {
        this(symbol, new LocalSequence());
    }

    /**
     * Creates an order book for {@code symbol} using an externally supplied trade ID generator
     * (for globally unique trade IDs across multiple concurrent books).
     */
    public OrderBook(String symbol, LongSupplier tradeIdGenerator) {
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol must not be null or blank");
        }
        this.symbol = symbol;
        this.tradeIdGenerator = Objects.requireNonNull(tradeIdGenerator, "tradeIdGenerator must not be null");
    }

    /**
     * Returns the instrument symbol managed by this book.
     */
    public String symbol() {
        return symbol;
    }

    /**
     * Submits a new order using {@code order.timestampNanos()} as the execution timestamp.
     */
    public MatchResult submit(Order order) {
        Objects.requireNonNull(order, "order must not be null");
        return submit(order, order.timestampNanos());
    }

    /**
     * Matches an incoming order against the opposing side under strict price-time priority.
     *
     * <p>Executions occur at the resting (maker) order's price. Any unfilled remainder of a
     * {@link OrderType#LIMIT} order rests on the book; any unfilled remainder of a
     * {@link OrderType#MARKET} order is cancelled immediately.
     */
    public MatchResult submit(Order order, long executionTimestampNanos) {
        validateIncoming(order);
        if (executionTimestampNanos < 0) {
            throw new IllegalArgumentException(
                    "executionTimestampNanos must be non-negative: " + executionTimestampNanos);
        }

        Order working = order;
        List<Trade> trades = new ArrayList<>();
        List<Order> makerUpdates = new ArrayList<>();

        NavigableMap<Long, PriceLevel> oppositeBook = sideBook(working.side().opposite());

        while (working.isActive() && !oppositeBook.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppositeBook.firstEntry();
            long bestPrice = bestEntry.getKey();
            if (!canMatch(working, bestPrice)) {
                break;
            }

            PriceLevel level = bestEntry.getValue();
            while (working.isActive() && !level.isEmpty()) {
                Order maker = level.peekFirst();
                long fillQuantity = Math.min(working.remainingQuantity(), maker.remainingQuantity());

                Order updatedMaker = maker.withFill(fillQuantity);
                working = working.withFill(fillQuantity);

                if (updatedMaker.isFilled()) {
                    level.removeFirst();
                    orderIndex.remove(maker.orderId());
                } else {
                    // Preserves the maker's FIFO position at the head of the price level.
                    level.replaceFirst(maker, updatedMaker);
                }

                trades.add(createTrade(working, maker, bestPrice, fillQuantity, executionTimestampNanos));
                makerUpdates.add(updatedMaker);
            }

            if (level.isEmpty()) {
                oppositeBook.pollFirstEntry();
            }
        }

        if (working.isActive()) {
            if (working.type() == OrderType.LIMIT) {
                restOnBook(working);
            } else {
                working = working.withCancelled();
            }
        }

        return new MatchResult(working, trades, makerUpdates);
    }

    /**
     * Cancels and removes a resting order by ID, deleting its price level if it becomes empty.
     *
     * @return the cancelled order, or {@link Optional#empty()} if the order is not resting
     */
    public Optional<Order> cancel(long orderId) {
        OrderLocation location = orderIndex.remove(orderId);
        if (location == null) {
            return Optional.empty();
        }

        NavigableMap<Long, PriceLevel> book = sideBook(location.side());
        PriceLevel level = book.get(location.priceTicks());
        Order removed = level.remove(orderId);
        if (level.isEmpty()) {
            book.remove(location.priceTicks());
        }
        return Optional.of(removed.withCancelled());
    }

    /**
     * Returns the current immutable state of a resting order, if present on the book.
     */
    public Optional<Order> getOrder(long orderId) {
        OrderLocation location = orderIndex.get(orderId);
        if (location == null) {
            return Optional.empty();
        }
        PriceLevel level = sideBook(location.side()).get(location.priceTicks());
        return Optional.ofNullable(level == null ? null : level.get(orderId));
    }

    /**
     * Returns the highest bid price in ticks, if any.
     */
    public OptionalLong bestBid() {
        return bids.isEmpty() ? OptionalLong.empty() : OptionalLong.of(bids.firstKey());
    }

    /**
     * Returns the lowest ask price in ticks, if any.
     */
    public OptionalLong bestAsk() {
        return asks.isEmpty() ? OptionalLong.empty() : OptionalLong.of(asks.firstKey());
    }

    /**
     * Returns {@code bestAsk - bestBid} in ticks when both sides contain at least one order.
     */
    public OptionalLong spreadTicks() {
        if (bids.isEmpty() || asks.isEmpty()) {
            return OptionalLong.empty();
        }
        return OptionalLong.of(Math.subtractExact(asks.firstKey(), bids.firstKey()));
    }

    /**
     * Returns the total number of resting orders across both sides of the book.
     */
    public int orderCount() {
        return orderIndex.size();
    }

    /**
     * Returns the number of active bid price levels.
     */
    public int bidLevelCount() {
        return bids.size();
    }

    /**
     * Returns the number of active ask price levels.
     */
    public int askLevelCount() {
        return asks.size();
    }

    /**
     * Returns an immutable full-depth snapshot of the order book.
     */
    public OrderBookSnapshot snapshot() {
        return snapshot(Integer.MAX_VALUE);
    }

    /**
     * Returns an immutable snapshot containing at most {@code maxLevelsPerSide} price levels per side.
     */
    public OrderBookSnapshot snapshot(int maxLevelsPerSide) {
        if (maxLevelsPerSide <= 0) {
            throw new IllegalArgumentException("maxLevelsPerSide must be positive: " + maxLevelsPerSide);
        }
        return new OrderBookSnapshot(
                symbol,
                snapshotSide(bids, maxLevelsPerSide),
                snapshotSide(asks, maxLevelsPerSide),
                orderIndex.size()
        );
    }

    private void validateIncoming(Order order) {
        Objects.requireNonNull(order, "order must not be null");
        if (!symbol.equals(order.symbol())) {
            throw new IllegalArgumentException(
                    "Order symbol " + order.symbol() + " does not match book symbol " + symbol);
        }
        if (order.status() != OrderStatus.NEW) {
            throw new IllegalArgumentException(
                    "Incoming order must have status NEW, got: " + order.status());
        }
        if (orderIndex.containsKey(order.orderId())) {
            throw new IllegalArgumentException("Duplicate orderId on book: " + order.orderId());
        }
    }

    private boolean canMatch(Order taker, long restingPriceTicks) {
        if (taker.type() == OrderType.MARKET) {
            return true;
        }
        return taker.side() == OrderSide.BUY
                ? restingPriceTicks <= taker.priceTicks()
                : restingPriceTicks >= taker.priceTicks();
    }

    private void restOnBook(Order order) {
        NavigableMap<Long, PriceLevel> book = sideBook(order.side());
        PriceLevel level = book.computeIfAbsent(order.priceTicks(), ignored -> new PriceLevel());
        level.add(order);
        orderIndex.put(order.orderId(), new OrderLocation(order.side(), order.priceTicks()));
    }

    private Trade createTrade(
            Order taker,
            Order maker,
            long executionPriceTicks,
            long fillQuantity,
            long executionTimestampNanos
    ) {
        boolean takerIsBuy = taker.side() == OrderSide.BUY;
        long buyOrderId = takerIsBuy ? taker.orderId() : maker.orderId();
        long sellOrderId = takerIsBuy ? maker.orderId() : taker.orderId();
        String buyerAccountId = takerIsBuy ? taker.accountId() : maker.accountId();
        String sellerAccountId = takerIsBuy ? maker.accountId() : taker.accountId();

        return new Trade(
                tradeIdGenerator.getAsLong(),
                symbol,
                buyOrderId,
                sellOrderId,
                buyerAccountId,
                sellerAccountId,
                executionPriceTicks,
                fillQuantity,
                taker.side(),
                executionTimestampNanos
        );
    }

    private NavigableMap<Long, PriceLevel> sideBook(OrderSide side) {
        return side == OrderSide.BUY ? bids : asks;
    }

    private static List<PriceLevelSnapshot> snapshotSide(
            NavigableMap<Long, PriceLevel> book,
            int maxLevels
    ) {
        int capacity = Math.min(book.size(), maxLevels);
        List<PriceLevelSnapshot> levels = new ArrayList<>(capacity);
        for (Map.Entry<Long, PriceLevel> entry : book.entrySet()) {
            if (levels.size() >= maxLevels) {
                break;
            }
            PriceLevel level = entry.getValue();
            levels.add(new PriceLevelSnapshot(entry.getKey(), level.totalQuantity(), level.size()));
        }
        return levels;
    }

    private record OrderLocation(OrderSide side, long priceTicks) {
    }

    private static final class LocalSequence implements LongSupplier {
        private long next = 1L;

        @Override
        public long getAsLong() {
            return next++;
        }
    }

    private static final class PriceLevel {
        private final LinkedHashMap<Long, Order> orders = new LinkedHashMap<>();
        private long totalQuantity;

        void add(Order order) {
            totalQuantity = Math.addExact(totalQuantity, order.remainingQuantity());
            orders.put(order.orderId(), order);
        }

        Order peekFirst() {
            return orders.entrySet().iterator().next().getValue();
        }

        void replaceFirst(Order previous, Order updated) {
            long filled = previous.remainingQuantity() - updated.remainingQuantity();
            totalQuantity -= filled;
            // LinkedHashMap.put on an existing key updates the value without altering FIFO order.
            orders.put(previous.orderId(), updated);
        }

        void removeFirst() {
            var iterator = orders.entrySet().iterator();
            Order removed = iterator.next().getValue();
            iterator.remove();
            totalQuantity -= removed.remainingQuantity();
        }

        Order remove(long orderId) {
            Order removed = orders.remove(orderId);
            totalQuantity -= removed.remainingQuantity();
            return removed;
        }

        Order get(long orderId) {
            return orders.get(orderId);
        }

        boolean isEmpty() {
            return orders.isEmpty();
        }

        int size() {
            return orders.size();
        }

        long totalQuantity() {
            return totalQuantity;
        }
    }
}
