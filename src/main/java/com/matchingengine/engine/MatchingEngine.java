package com.matchingengine.engine;

import com.matchingengine.ledger.DoubleEntryLedger;
import com.matchingengine.model.LedgerEntry;
import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.model.OrderType;
import com.matchingengine.model.SelfTradePreventionPolicy;
import com.matchingengine.model.TimeInForce;
import com.matchingengine.model.Trade;
import com.matchingengine.orderbook.MatchResult;
import com.matchingengine.orderbook.OrderBook;
import com.matchingengine.orderbook.OrderBookSnapshot;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe concurrent order matching and settlement engine.
 *
 * <p>Uses striped {@link ReentrantLock}s keyed by instrument symbol to allow parallel matching
 * across independent symbols while preserving strict single-symbol price-time priority.
 *
 * <p><strong>Deadlock freedom:</strong> Every operation acquires at most one stripe lock and,
 * when settling trades, acquires the leaf lock inside {@link DoubleEntryLedger}. The lock
 * graph is a strict DAG ({@code StripeLock -> LedgerLock}).
 */
public final class MatchingEngine implements AutoCloseable {

    public static final String DEFAULT_QUOTE_CURRENCY = "USD";
    public static final int DEFAULT_STRIPE_COUNT = 64;

    private final DoubleEntryLedger ledger;
    private final String quoteCurrency;
    private final SelfTradePreventionPolicy stpPolicy;
    private final ReentrantLock[] stripeLocks;
    private final int stripeMask;
    private final ExecutorService executor;
    private final long originNanos = System.nanoTime();

    private final ConcurrentHashMap<String, OrderBook> orderBooks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> orderSymbolIndex = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Order> orderHistory = new ConcurrentHashMap<>();

    private final AtomicLong orderIdSequence = new AtomicLong(1L);
    private final AtomicLong sequenceNumber = new AtomicLong(1L);
    private final AtomicLong tradeIdSequence = new AtomicLong(1L);
    private final AtomicLong totalOrdersProcessed = new AtomicLong(0L);
    private final AtomicLong totalTradesExecuted = new AtomicLong(0L);
    private final AtomicLong totalCancelledOrders = new AtomicLong(0L);

    /**
     * Creates a matching engine using {@value #DEFAULT_QUOTE_CURRENCY},
     * {@value #DEFAULT_STRIPE_COUNT} lock stripes, STP disabled, and a default worker pool.
     */
    public MatchingEngine(DoubleEntryLedger ledger) {
        this(
                ledger,
                DEFAULT_QUOTE_CURRENCY,
                DEFAULT_STRIPE_COUNT,
                Math.max(2, Runtime.getRuntime().availableProcessors()),
                SelfTradePreventionPolicy.NONE
        );
    }

    /**
     * Creates a matching engine with explicit quote currency, stripe count, and async worker threads
     * (self-trade prevention disabled).
     */
    public MatchingEngine(
            DoubleEntryLedger ledger,
            String quoteCurrency,
            int stripeCount,
            int workerThreads
    ) {
        this(ledger, quoteCurrency, stripeCount, workerThreads, SelfTradePreventionPolicy.NONE);
    }

    /**
     * Creates a matching engine with explicit quote currency, stripe count, worker threads, and STP policy.
     *
     * @param ledger        double-entry ledger receiving atomic trade settlements
     * @param quoteCurrency quote/cash asset code (e.g., {@code "USD"})
     * @param stripeCount   number of lock stripes (must be a positive power of two)
     * @param workerThreads number of threads in the async execution pool (must be positive)
     * @param stpPolicy     self-trade prevention policy applied to all order books
     */
    public MatchingEngine(
            DoubleEntryLedger ledger,
            String quoteCurrency,
            int stripeCount,
            int workerThreads,
            SelfTradePreventionPolicy stpPolicy
    ) {
        this.ledger = Objects.requireNonNull(ledger, "ledger must not be null");
        if (quoteCurrency == null || quoteCurrency.isBlank()) {
            throw new IllegalArgumentException("quoteCurrency must not be null or blank");
        }
        if (stripeCount <= 0 || (stripeCount & (stripeCount - 1)) != 0) {
            throw new IllegalArgumentException("stripeCount must be a positive power of two: " + stripeCount);
        }
        if (workerThreads <= 0) {
            throw new IllegalArgumentException("workerThreads must be positive: " + workerThreads);
        }

        this.quoteCurrency = quoteCurrency;
        this.stpPolicy = Objects.requireNonNull(stpPolicy, "stpPolicy must not be null");
        this.stripeLocks = new ReentrantLock[stripeCount];
        for (int i = 0; i < stripeCount; i++) {
            this.stripeLocks[i] = new ReentrantLock();
        }
        this.stripeMask = stripeCount - 1;

        AtomicInteger threadId = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(workerThreads, runnable -> {
            Thread thread = new Thread(runnable, "matching-worker-" + threadId.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Synchronously submits a {@link OrderType#LIMIT} {@link TimeInForce#GTC} order.
     */
    public ExecutionReport submitLimitOrder(
            String accountId,
            String symbol,
            OrderSide side,
            long priceTicks,
            long quantity
    ) {
        return submitLimitOrder(accountId, symbol, side, priceTicks, quantity, TimeInForce.GTC);
    }

    /**
     * Synchronously submits a {@link OrderType#LIMIT} order with an explicit {@link TimeInForce}.
     */
    public ExecutionReport submitLimitOrder(
            String accountId,
            String symbol,
            OrderSide side,
            long priceTicks,
            long quantity,
            TimeInForce timeInForce
    ) {
        validateSubmission(accountId, symbol, side, OrderType.LIMIT, priceTicks, quantity, timeInForce);
        return submitInternal(accountId, symbol, side, OrderType.LIMIT, priceTicks, quantity, timeInForce);
    }

    /**
     * Synchronously submits a {@link OrderType#MARKET} {@link TimeInForce#IOC} order.
     */
    public ExecutionReport submitMarketOrder(
            String accountId,
            String symbol,
            OrderSide side,
            long quantity
    ) {
        return submitMarketOrder(accountId, symbol, side, quantity, TimeInForce.IOC);
    }

    /**
     * Synchronously submits a {@link OrderType#MARKET} order with {@link TimeInForce#IOC} or {@link TimeInForce#FOK}.
     */
    public ExecutionReport submitMarketOrder(
            String accountId,
            String symbol,
            OrderSide side,
            long quantity,
            TimeInForce timeInForce
    ) {
        validateSubmission(accountId, symbol, side, OrderType.MARKET, 0L, quantity, timeInForce);
        return submitInternal(accountId, symbol, side, OrderType.MARKET, 0L, quantity, timeInForce);
    }

    /**
     * Asynchronously submits a {@link OrderType#LIMIT} {@link TimeInForce#GTC} order on the worker pool.
     */
    public CompletableFuture<ExecutionReport> submitLimitOrderAsync(
            String accountId,
            String symbol,
            OrderSide side,
            long priceTicks,
            long quantity
    ) {
        validateSubmission(accountId, symbol, side, OrderType.LIMIT, priceTicks, quantity, TimeInForce.GTC);
        return CompletableFuture.supplyAsync(
                () -> submitInternal(accountId, symbol, side, OrderType.LIMIT, priceTicks, quantity, TimeInForce.GTC),
                executor
        );
    }

    /**
     * Asynchronously submits a {@link OrderType#MARKET} {@link TimeInForce#IOC} order on the worker pool.
     */
    public CompletableFuture<ExecutionReport> submitMarketOrderAsync(
            String accountId,
            String symbol,
            OrderSide side,
            long quantity
    ) {
        validateSubmission(accountId, symbol, side, OrderType.MARKET, 0L, quantity, TimeInForce.IOC);
        return CompletableFuture.supplyAsync(
                () -> submitInternal(accountId, symbol, side, OrderType.MARKET, 0L, quantity, TimeInForce.IOC),
                executor
        );
    }

    /**
     * Amends (cancel/replaces) a resting limit order. Size reductions at the same price
     * retain FIFO priority; price changes or size increases lose priority and may cross.
     *
     * @return the execution report for the amended order, or {@link Optional#empty()} if not resting
     */
    public Optional<ExecutionReport> amendOrder(long orderId, long newPriceTicks, long newQuantity) {
        if (newPriceTicks <= 0) {
            throw new IllegalArgumentException("newPriceTicks must be positive: " + newPriceTicks);
        }
        if (newQuantity <= 0) {
            throw new IllegalArgumentException("newQuantity must be positive: " + newQuantity);
        }

        long startNanos = System.nanoTime();
        String symbol = orderSymbolIndex.get(orderId);
        if (symbol == null) {
            return Optional.empty();
        }

        ReentrantLock lock = stripeLock(symbol);
        lock.lock();
        try {
            OrderBook book = orderBooks.get(symbol);
            if (book == null) {
                return Optional.empty();
            }
            long seq = sequenceNumber.getAndIncrement();
            long timestampNanos = monotonicTimestampNanos();
            Optional<MatchResult> maybeResult = book.amend(orderId, newPriceTicks, newQuantity, seq, timestampNanos);
            if (maybeResult.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(settleAndRecord(symbol, maybeResult.get(), startNanos, false));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Attempts to cancel a resting order by ID.
     *
     * @return the cancelled order if it was resting on its book, or {@link Optional#empty()}
     *         if unknown, already filled, or already cancelled
     */
    public Optional<Order> cancelOrder(long orderId) {
        String symbol = orderSymbolIndex.get(orderId);
        if (symbol == null) {
            return Optional.empty();
        }

        ReentrantLock lock = stripeLock(symbol);
        lock.lock();
        try {
            OrderBook book = orderBooks.get(symbol);
            if (book == null) {
                return Optional.empty();
            }
            Optional<Order> cancelled = book.cancel(orderId);
            if (cancelled.isPresent()) {
                orderSymbolIndex.remove(orderId);
                orderHistory.put(orderId, cancelled.get());
                totalCancelledOrders.incrementAndGet();
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Asynchronously attempts to cancel a resting order on the engine's worker pool.
     */
    public CompletableFuture<Optional<Order>> cancelOrderAsync(long orderId) {
        return CompletableFuture.supplyAsync(() -> cancelOrder(orderId), executor);
    }

    /**
     * Returns the latest immutable state observed for {@code orderId}, if known.
     */
    public Optional<Order> getOrder(long orderId) {
        return Optional.ofNullable(orderHistory.get(orderId));
    }

    /**
     * Returns a consistent point-in-time full-depth snapshot for {@code symbol}.
     */
    public Optional<OrderBookSnapshot> snapshot(String symbol) {
        return snapshot(symbol, Integer.MAX_VALUE);
    }

    /**
     * Returns a consistent point-in-time bounded-depth snapshot for {@code symbol}.
     */
    public Optional<OrderBookSnapshot> snapshot(String symbol, int maxLevelsPerSide) {
        Objects.requireNonNull(symbol, "symbol must not be null");
        if (maxLevelsPerSide <= 0) {
            throw new IllegalArgumentException("maxLevelsPerSide must be positive: " + maxLevelsPerSide);
        }

        ReentrantLock lock = stripeLock(symbol);
        lock.lock();
        try {
            OrderBook book = orderBooks.get(symbol);
            return book == null ? Optional.empty() : Optional.of(book.snapshot(maxLevelsPerSide));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns an immutable view of active instrument symbols that have received orders.
     */
    public Set<String> symbols() {
        return Set.copyOf(orderBooks.keySet());
    }

    /**
     * Returns the backing double-entry ledger.
     */
    public DoubleEntryLedger ledger() {
        return ledger;
    }

    /**
     * Returns the configured quote/cash currency.
     */
    public String quoteCurrency() {
        return quoteCurrency;
    }

    /**
     * Returns the configured self-trade prevention policy.
     */
    public SelfTradePreventionPolicy selfTradePreventionPolicy() {
        return stpPolicy;
    }

    /**
     * Returns the configured number of symbol lock stripes.
     */
    public int stripeCount() {
        return stripeLocks.length;
    }

    /**
     * Returns the total number of submitted orders processed.
     */
    public long totalOrdersProcessed() {
        return totalOrdersProcessed.get();
    }

    /**
     * Returns the total number of trades executed and settled.
     */
    public long totalTradesExecuted() {
        return totalTradesExecuted.get();
    }

    /**
     * Returns the total number of resting orders cancelled (explicitly or via STP).
     */
    public long totalCancelledOrders() {
        return totalCancelledOrders.get();
    }

    /**
     * Gracefully shuts down the async worker pool. Does not close the caller-owned ledger.
     */
    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private ExecutionReport submitInternal(
            String accountId,
            String symbol,
            OrderSide side,
            OrderType type,
            long priceTicks,
            long quantity,
            TimeInForce timeInForce
    ) {
        long startNanos = System.nanoTime();
        long orderId = orderIdSequence.getAndIncrement();

        ReentrantLock lock = stripeLock(symbol);
        lock.lock();
        try {
            long seq = sequenceNumber.getAndIncrement();
            long timestampNanos = monotonicTimestampNanos();

            Order order = type == OrderType.LIMIT
                    ? Order.limit(orderId, accountId, symbol, side, priceTicks, quantity, seq, timestampNanos, timeInForce)
                    : Order.market(orderId, accountId, symbol, side, quantity, seq, timestampNanos, timeInForce);

            OrderBook book = orderBooks.computeIfAbsent(
                    symbol, s -> new OrderBook(s, tradeIdSequence::getAndIncrement, stpPolicy));

            MatchResult matchResult = book.submit(order, timestampNanos);
            return settleAndRecord(symbol, matchResult, startNanos, true);
        } finally {
            lock.unlock();
        }
    }

    private ExecutionReport settleAndRecord(
            String symbol,
            MatchResult matchResult,
            long startNanos,
            boolean isNewOrder
    ) {
        List<LedgerEntry> ledgerEntries = new ArrayList<>(matchResult.trades().size() * 4);
        for (Trade trade : matchResult.trades()) {
            ledgerEntries.addAll(ledger.settleTrade(trade, quoteCurrency));
        }

        for (Order updatedMaker : matchResult.updatedMakerOrders()) {
            orderHistory.put(updatedMaker.orderId(), updatedMaker);
            if (updatedMaker.isFilled()) {
                orderSymbolIndex.remove(updatedMaker.orderId());
            }
        }

        for (Order cancelledMaker : matchResult.cancelledMakerOrders()) {
            orderHistory.put(cancelledMaker.orderId(), cancelledMaker);
            orderSymbolIndex.remove(cancelledMaker.orderId());
            totalCancelledOrders.incrementAndGet();
        }

        Order finalOrder = matchResult.finalOrder();
        orderHistory.put(finalOrder.orderId(), finalOrder);
        if (matchResult.isRestingOnBook()) {
            orderSymbolIndex.put(finalOrder.orderId(), symbol);
        } else {
            orderSymbolIndex.remove(finalOrder.orderId());
        }

        if (isNewOrder) {
            totalOrdersProcessed.incrementAndGet();
        }
        totalTradesExecuted.addAndGet(matchResult.trades().size());

        long latencyNanos = Math.max(0L, System.nanoTime() - startNanos);
        return new ExecutionReport(
                finalOrder,
                matchResult.trades(),
                ledgerEntries,
                matchResult.updatedMakerOrders(),
                latencyNanos
        );
    }

    private void validateSubmission(
            String accountId,
            String symbol,
            OrderSide side,
            OrderType type,
            long priceTicks,
            long quantity,
            TimeInForce timeInForce
    ) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("accountId must not be null or blank");
        }
        if (symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("symbol must not be null or blank");
        }
        if (quoteCurrency.equals(symbol)) {
            throw new IllegalArgumentException("symbol must differ from quoteCurrency: " + symbol);
        }
        Objects.requireNonNull(side, "side must not be null");
        Objects.requireNonNull(timeInForce, "timeInForce must not be null");
        if (type == OrderType.LIMIT && priceTicks <= 0) {
            throw new IllegalArgumentException("LIMIT order priceTicks must be positive: " + priceTicks);
        }
        if (type == OrderType.MARKET && timeInForce == TimeInForce.GTC) {
            throw new IllegalArgumentException("MARKET order cannot use GTC timeInForce; use IOC or FOK");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive: " + quantity);
        }
    }

    private ReentrantLock stripeLock(String symbol) {
        int index = (symbol.hashCode() & 0x7fffffff) & stripeMask;
        return stripeLocks[index];
    }

    private long monotonicTimestampNanos() {
        return Math.max(0L, System.nanoTime() - originNanos);
    }
}
