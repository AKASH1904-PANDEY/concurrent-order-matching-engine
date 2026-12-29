package com.matchingengine.cli;

import com.matchingengine.engine.ExecutionReport;
import com.matchingengine.engine.MatchingEngine;
import com.matchingengine.ledger.DoubleEntryLedger;
import com.matchingengine.ledger.LedgerInvariantReport;
import com.matchingengine.model.Order;
import com.matchingengine.model.OrderSide;
import com.matchingengine.orderbook.OrderBookSnapshot;
import com.matchingengine.orderbook.OrderBookSnapshot.PriceLevelSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Scanner;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Interactive CLI and concurrent benchmark harness for the Order Matching &amp; Ledger Engine.
 *
 * <p>Run with default flags for a multi-threaded benchmark, pass {@code --interactive}
 * for a command menu, or pass {@code --help} for usage.
 */
public final class SimulationMain {

    private static final Logger log = LoggerFactory.getLogger(SimulationMain.class);
    private static final String QUOTE_CURRENCY = MatchingEngine.DEFAULT_QUOTE_CURRENCY;
    private static final long INITIAL_CASH_PER_ACCOUNT = 500_000_000L;
    private static final long INITIAL_ASSET_PER_ACCOUNT = 100_000L;
    private static final long BASE_PRICE_TICKS = 10_000L;
    private static final int PRICE_SPREAD_RANGE = 100;

    private SimulationMain() {
    }

    /**
     * Configuration parsed from CLI arguments.
     */
    public record SimulationConfig(
            int threads,
            int totalOrders,
            int warmupOrders,
            int accounts,
            int cancelPercent,
            int marketOrderPercent,
            int stripes,
            List<String> symbols,
            Path journalPath,
            boolean interactive,
            boolean showHelp
    ) {
        public SimulationConfig {
            if (threads <= 0) {
                throw new IllegalArgumentException("threads must be positive: " + threads);
            }
            if (totalOrders <= 0) {
                throw new IllegalArgumentException("orders must be positive: " + totalOrders);
            }
            if (warmupOrders < 0) {
                throw new IllegalArgumentException("warmup must be non-negative: " + warmupOrders);
            }
            if (accounts < 2) {
                throw new IllegalArgumentException("accounts must be at least 2: " + accounts);
            }
            if (cancelPercent < 0 || cancelPercent > 100) {
                throw new IllegalArgumentException("cancel-percent must be in [0, 100]: " + cancelPercent);
            }
            if (marketOrderPercent < 0 || marketOrderPercent > 100) {
                throw new IllegalArgumentException("market-percent must be in [0, 100]: " + marketOrderPercent);
            }
            if (stripes <= 0 || (stripes & (stripes - 1)) != 0) {
                throw new IllegalArgumentException("stripes must be a positive power of two: " + stripes);
            }
            symbols = List.copyOf(symbols);
            if (symbols.isEmpty()) {
                throw new IllegalArgumentException("at least one symbol is required");
            }
        }

        public static SimulationConfig defaults() {
            return new SimulationConfig(
                    Math.max(2, Runtime.getRuntime().availableProcessors()),
                    20_000,
                    2_000,
                    16,
                    15,
                    10,
                    MatchingEngine.DEFAULT_STRIPE_COUNT,
                    List.of("AAPL", "MSFT", "GOOG", "BTC"),
                    null,
                    false,
                    false
            );
        }
    }

    /**
     * Immutable summary of a completed concurrent benchmark run.
     */
    public record BenchmarkResult(
            SimulationConfig config,
            long elapsedNanos,
            long ordersProcessed,
            long tradesExecuted,
            long cancelAttempts,
            long cancelsSucceeded,
            long ledgerEntries,
            long minLatencyNanos,
            long p50LatencyNanos,
            long p95LatencyNanos,
            long p99LatencyNanos,
            long p999LatencyNanos,
            long maxLatencyNanos,
            long replayDurationNanos,
            boolean invariantsValid,
            boolean supplyConserved,
            boolean replayMatched,
            List<OrderBookSnapshot> topOfBookSnapshots
    ) {
    }

    public static void main(String[] args) throws Exception {
        SimulationConfig config = parseArgs(args);
        if (config.showHelp()) {
            printUsage();
            return;
        }
        if (config.interactive()) {
            runInteractiveCli(config);
            return;
        }

        BenchmarkResult result = runBenchmark(config);
        printBenchmarkReport(result);

        if (!result.invariantsValid() || !result.supplyConserved() || !result.replayMatched()) {
            log.error("Verification failed: invariantsValid={}, supplyConserved={}, replayMatched={}",
                    result.invariantsValid(), result.supplyConserved(), result.replayMatched());
            System.exit(1);
        }
    }

    /**
     * Parses command-line options into an immutable {@link SimulationConfig}.
     */
    public static SimulationConfig parseArgs(String[] args) {
        SimulationConfig base = SimulationConfig.defaults();
        int threads = base.threads();
        int orders = base.totalOrders();
        int warmup = base.warmupOrders();
        int accounts = base.accounts();
        int cancelPercent = base.cancelPercent();
        int marketPercent = base.marketOrderPercent();
        int stripes = base.stripes();
        List<String> symbols = base.symbols();
        Path journalPath = base.journalPath();
        boolean interactive = false;
        boolean showHelp = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> showHelp = true;
                case "-i", "--interactive" -> interactive = true;
                case "--threads" -> threads = Integer.parseInt(requireValue(args, ++i, arg));
                case "--orders" -> orders = Integer.parseInt(requireValue(args, ++i, arg));
                case "--warmup" -> warmup = Integer.parseInt(requireValue(args, ++i, arg));
                case "--accounts" -> accounts = Integer.parseInt(requireValue(args, ++i, arg));
                case "--cancel-percent" -> cancelPercent = Integer.parseInt(requireValue(args, ++i, arg));
                case "--market-percent" -> marketPercent = Integer.parseInt(requireValue(args, ++i, arg));
                case "--stripes" -> stripes = Integer.parseInt(requireValue(args, ++i, arg));
                case "--symbols" -> symbols = parseSymbols(requireValue(args, ++i, arg));
                case "--journal" -> journalPath = Path.of(requireValue(args, ++i, arg));
                default -> throw new IllegalArgumentException("Unknown argument: " + arg + " (use --help)");
            }
        }

        return new SimulationConfig(
                threads, orders, warmup, accounts, cancelPercent, marketPercent,
                stripes, symbols, journalPath, interactive, showHelp
        );
    }

    /**
     * Executes a warmed-up multi-threaded matching and settlement benchmark, followed by
     * full double-entry invariant verification and deterministic journal replay.
     */
    public static BenchmarkResult runBenchmark(SimulationConfig config) throws Exception {
        if (config.warmupOrders() > 0) {
            runWarmup(config);
        }

        Path journalPath = config.journalPath();
        if (journalPath != null && Files.exists(journalPath)) {
            Files.delete(journalPath);
        }

        Map<String, Long> expectedSupply = new HashMap<>();
        expectedSupply.put(QUOTE_CURRENCY, INITIAL_CASH_PER_ACCOUNT * config.accounts());
        for (String symbol : config.symbols()) {
            expectedSupply.put(symbol, INITIAL_ASSET_PER_ACCOUNT * config.accounts());
        }

        long[] allLatencies = new long[config.totalOrders()];
        AtomicLong cancelAttempts = new AtomicLong(0L);
        ConcurrentLinkedQueue<Long> restingOrderIds = new ConcurrentLinkedQueue<>();

        LedgerInvariantReport report;
        boolean replayMatched;
        long replayNanos;
        long elapsedNanos;
        long ordersProcessed;
        long tradesExecuted;
        long cancelsSucceeded;
        long ledgerEntries;
        List<OrderBookSnapshot> snapshots = new ArrayList<>(config.symbols().size());

        try (DoubleEntryLedger ledger = journalPath == null
                ? new DoubleEntryLedger()
                : new DoubleEntryLedger(journalPath);
             MatchingEngine engine = new MatchingEngine(ledger, QUOTE_CURRENCY, config.stripes(), config.threads())) {

            seedAccounts(ledger, config);

            int threads = config.threads();
            int baseOrders = config.totalOrders() / threads;
            int remainder = config.totalOrders() % threads;

            long[][] perThreadLatencies = new long[threads][];
            int[] offsets = new int[threads];
            int runningOffset = 0;
            for (int t = 0; t < threads; t++) {
                int count = baseOrders + (t < remainder ? 1 : 0);
                perThreadLatencies[t] = new long[count];
                offsets[t] = runningOffset;
                runningOffset += count;
            }

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>(threads);
            long startTime;

            try {
                for (int t = 0; t < threads; t++) {
                    int orderCount = perThreadLatencies[t].length;
                    long[] latencies = perThreadLatencies[t];
                    int seed = 42_000 + t * 997;

                    futures.add(pool.submit(() -> {
                        Random random = new Random(seed);
                        List<String> symbols = config.symbols();
                        int symbolCount = symbols.size();
                        int accountCount = config.accounts();
                        int cancelPct = config.cancelPercent();
                        int marketPct = config.marketOrderPercent();

                        startGate.await();
                        for (int i = 0; i < orderCount; i++) {
                            String account = "acct-" + random.nextInt(accountCount);
                            String symbol = symbols.get(random.nextInt(symbolCount));
                            OrderSide side = random.nextBoolean() ? OrderSide.BUY : OrderSide.SELL;
                            long qty = 1L + random.nextInt(25);

                            ExecutionReport exec;
                            if (random.nextInt(100) < marketPct) {
                                exec = engine.submitMarketOrder(account, symbol, side, qty);
                            } else {
                                long priceTicks = BASE_PRICE_TICKS + random.nextInt(PRICE_SPREAD_RANGE);
                                exec = engine.submitLimitOrder(account, symbol, side, priceTicks, qty);
                            }
                            latencies[i] = exec.latencyNanos();

                            if (exec.finalOrder().isActive()) {
                                restingOrderIds.add(exec.finalOrder().orderId());
                            }
                            if (cancelPct > 0 && random.nextInt(100) < cancelPct) {
                                Long candidate = restingOrderIds.poll();
                                if (candidate != null) {
                                    cancelAttempts.incrementAndGet();
                                    engine.cancelOrder(candidate);
                                }
                            }
                        }
                        return null;
                    }));
                }

                startTime = System.nanoTime();
                startGate.countDown();
                for (Future<?> future : futures) {
                    future.get(120, TimeUnit.SECONDS);
                }
                elapsedNanos = Math.max(1L, System.nanoTime() - startTime);
            } finally {
                pool.shutdownNow();
            }

            for (int t = 0; t < threads; t++) {
                System.arraycopy(perThreadLatencies[t], 0, allLatencies, offsets[t], perThreadLatencies[t].length);
            }
            Arrays.sort(allLatencies);

            ordersProcessed = engine.totalOrdersProcessed();
            tradesExecuted = engine.totalTradesExecuted();
            cancelsSucceeded = engine.totalCancelledOrders();
            ledgerEntries = ledger.entryCount();

            for (String symbol : config.symbols()) {
                engine.snapshot(symbol, 5).ifPresent(snapshots::add);
            }

            report = ledger.verifyInvariants();

            long replayStart = System.nanoTime();
            try (DoubleEntryLedger replayed = journalPath == null
                    ? DoubleEntryLedger.replay(ledger.journalSnapshot())
                    : DoubleEntryLedger.replayFromJournal(journalPath)) {
                replayNanos = Math.max(0L, System.nanoTime() - replayStart);
                replayMatched = verifyReplayParity(ledger, replayed, config.accounts());
            }
        }

        boolean supplyConserved = expectedSupply.equals(report.totalUserSupplyByAsset());
        return new BenchmarkResult(
                config,
                elapsedNanos,
                ordersProcessed,
                tradesExecuted,
                cancelAttempts.get(),
                cancelsSucceeded,
                ledgerEntries,
                allLatencies[0],
                percentile(allLatencies, 0.50),
                percentile(allLatencies, 0.95),
                percentile(allLatencies, 0.99),
                percentile(allLatencies, 0.999),
                allLatencies[allLatencies.length - 1],
                replayNanos,
                report.valid(),
                supplyConserved,
                replayMatched,
                snapshots
        );
    }

    private static void runWarmup(SimulationConfig config) {
        try (DoubleEntryLedger warmupLedger = new DoubleEntryLedger();
             MatchingEngine warmupEngine = new MatchingEngine(warmupLedger, QUOTE_CURRENCY, config.stripes(), config.threads())) {
            Random random = new Random(1L);
            for (int i = 0; i < config.warmupOrders(); i++) {
                String account = "acct-" + random.nextInt(config.accounts());
                String symbol = config.symbols().get(random.nextInt(config.symbols().size()));
                OrderSide side = random.nextBoolean() ? OrderSide.BUY : OrderSide.SELL;
                long priceTicks = BASE_PRICE_TICKS + random.nextInt(PRICE_SPREAD_RANGE);
                warmupEngine.submitLimitOrder(account, symbol, side, priceTicks, 5L);
            }
        }
    }

    private static void seedAccounts(DoubleEntryLedger ledger, SimulationConfig config) {
        for (int a = 0; a < config.accounts(); a++) {
            String account = "acct-" + a;
            ledger.deposit(account, QUOTE_CURRENCY, INITIAL_CASH_PER_ACCOUNT, 0L);
            for (String symbol : config.symbols()) {
                ledger.deposit(account, symbol, INITIAL_ASSET_PER_ACCOUNT, 0L);
            }
        }
    }

    private static boolean verifyReplayParity(DoubleEntryLedger live, DoubleEntryLedger replayed, int accounts) {
        if (live.entryCount() != replayed.entryCount() || live.settledTradeCount() != replayed.settledTradeCount()) {
            return false;
        }
        if (!replayed.verifyInvariants().valid()) {
            return false;
        }
        for (int a = 0; a < accounts; a++) {
            String account = "acct-" + a;
            if (!live.balancesForAccount(account).equals(replayed.balancesForAccount(account))) {
                return false;
            }
        }
        return true;
    }

    private static void runInteractiveCli(SimulationConfig initialConfig) throws Exception {
        try (Scanner scanner = new Scanner(System.in);
             DoubleEntryLedger ledger = initialConfig.journalPath() == null
                     ? new DoubleEntryLedger()
                     : new DoubleEntryLedger(initialConfig.journalPath());
             MatchingEngine engine = new MatchingEngine(ledger, QUOTE_CURRENCY, initialConfig.stripes(), initialConfig.threads())) {

            seedAccounts(ledger, initialConfig);
            System.out.println("=== Concurrent Order Matching & Ledger Engine (Interactive CLI) ===");
            System.out.printf("Seeded %d accounts (acct-0..acct-%d) with symbols %s%n",
                    initialConfig.accounts(), initialConfig.accounts() - 1, initialConfig.symbols());

            boolean running = true;
            while (running) {
                System.out.println("""
                        
                        Select an action:
                          [1] Run concurrent benchmark
                          [2] Submit LIMIT order
                          [3] Submit MARKET order
                          [4] Cancel order by ID
                          [5] Inspect order book snapshot (L2 depth)
                          [6] Inspect account balances
                          [7] Verify ledger invariants & replay
                          [8] Exit""");
                System.out.print("> ");
                if (!scanner.hasNextLine()) {
                    break;
                }
                String choice = scanner.nextLine().trim();
                try {
                    switch (choice) {
                        case "1" -> handleInteractiveBenchmark(scanner, initialConfig);
                        case "2" -> handleSubmitLimit(scanner, engine);
                        case "3" -> handleSubmitMarket(scanner, engine);
                        case "4" -> handleCancel(scanner, engine);
                        case "5" -> handleSnapshot(scanner, engine);
                        case "6" -> handleBalances(scanner, ledger);
                        case "7" -> handleAuditAndReplay(ledger, initialConfig.accounts());
                        case "8" -> running = false;
                        default -> System.out.println("Unknown option: " + choice);
                    }
                } catch (Exception e) {
                    System.out.println("Error: " + e.getMessage());
                }
            }
        }
    }

    private static void handleInteractiveBenchmark(Scanner scanner, SimulationConfig base) throws Exception {
        int threads = promptInt(scanner, "Threads", base.threads());
        int orders = promptInt(scanner, "Total orders", base.totalOrders());
        int cancelPct = promptInt(scanner, "Cancel percent (0-100)", base.cancelPercent());
        SimulationConfig custom = new SimulationConfig(
                threads, orders, base.warmupOrders(), base.accounts(), cancelPct,
                base.marketOrderPercent(), base.stripes(), base.symbols(), base.journalPath(), false, false
        );
        printBenchmarkReport(runBenchmark(custom));
    }

    private static void handleSubmitLimit(Scanner scanner, MatchingEngine engine) {
        String account = promptText(scanner, "Account", "acct-0");
        String symbol = promptText(scanner, "Symbol", "AAPL").toUpperCase(Locale.ROOT);
        OrderSide side = OrderSide.valueOf(promptText(scanner, "Side (BUY/SELL)", "BUY").toUpperCase(Locale.ROOT));
        long price = promptLong(scanner, "Price ticks", 10_000L);
        long qty = promptLong(scanner, "Quantity", 10L);
        ExecutionReport report = engine.submitLimitOrder(account, symbol, side, price, qty);
        printExecutionReport(report);
    }

    private static void handleSubmitMarket(Scanner scanner, MatchingEngine engine) {
        String account = promptText(scanner, "Account", "acct-1");
        String symbol = promptText(scanner, "Symbol", "AAPL").toUpperCase(Locale.ROOT);
        OrderSide side = OrderSide.valueOf(promptText(scanner, "Side (BUY/SELL)", "BUY").toUpperCase(Locale.ROOT));
        long qty = promptLong(scanner, "Quantity", 10L);
        ExecutionReport report = engine.submitMarketOrder(account, symbol, side, qty);
        printExecutionReport(report);
    }

    private static void handleCancel(Scanner scanner, MatchingEngine engine) {
        long orderId = promptLong(scanner, "Order ID", 1L);
        Optional<Order> cancelled = engine.cancelOrder(orderId);
        if (cancelled.isPresent()) {
            System.out.println("Cancelled order: " + cancelled.get());
        } else {
            System.out.println("Order " + orderId + " not resting (unknown, filled, or already cancelled).");
        }
    }

    private static void handleSnapshot(Scanner scanner, MatchingEngine engine) {
        String symbol = promptText(scanner, "Symbol", "AAPL").toUpperCase(Locale.ROOT);
        Optional<OrderBookSnapshot> snap = engine.snapshot(symbol, 10);
        if (snap.isEmpty()) {
            System.out.println("No order book found for " + symbol);
            return;
        }
        printSnapshot(snap.get());
    }

    private static void handleBalances(Scanner scanner, DoubleEntryLedger ledger) {
        String account = promptText(scanner, "Account", "acct-0");
        System.out.println("Balances for " + account + ": " + ledger.balancesForAccount(account));
    }

    private static void handleAuditAndReplay(DoubleEntryLedger ledger, int accounts) {
        LedgerInvariantReport report = ledger.verifyInvariants();
        long start = System.nanoTime();
        DoubleEntryLedger replayed = DoubleEntryLedger.replay(ledger.journalSnapshot());
        long replayMicros = (System.nanoTime() - start) / 1_000L;
        boolean matched = verifyReplayParity(ledger, replayed, accounts);
        System.out.printf("Invariants valid: %s | Entries: %d | Trades: %d | Net deltas: %s%n",
                report.valid(), report.totalEntries(), report.totalTradesSettled(), report.netAssetDeltas());
        System.out.printf("Replay parity: %s (replayed in %d us)%n", matched, replayMicros);
        if (!report.violations().isEmpty()) {
            System.out.println("Violations: " + report.violations());
        }
    }

    private static void printExecutionReport(ExecutionReport report) {
        System.out.printf("Order #%d status=%s filled=%d remaining=%d trades=%d latency=%s%n",
                report.finalOrder().orderId(),
                report.finalOrder().status(),
                report.finalOrder().filledQuantity(),
                report.finalOrder().remainingQuantity(),
                report.trades().size(),
                formatMicros(report.latencyNanos()));
        report.trades().forEach(trade -> System.out.println("  Trade: " + trade));
    }

    private static void printBenchmarkReport(BenchmarkResult result) {
        SimulationConfig cfg = result.config();
        double elapsedSeconds = result.elapsedNanos() / 1_000_000_000.0;
        double elapsedMs = result.elapsedNanos() / 1_000_000.0;
        double ordersPerSec = result.ordersProcessed() / elapsedSeconds;
        double tradesPerSec = result.tradesExecuted() / elapsedSeconds;
        double entriesPerSec = result.ledgerEntries() / elapsedSeconds;

        System.out.println("=================================================================");
        System.out.println("  Concurrent Order Matching & Ledger Engine - Benchmark Summary  ");
        System.out.println("=================================================================");
        System.out.printf("Config:   threads=%d | orders=%d | warmup=%d | accounts=%d | stripes=%d%n",
                cfg.threads(), cfg.totalOrders(), cfg.warmupOrders(), cfg.accounts(), cfg.stripes());
        System.out.printf("Symbols:  %s | cancel%%=%d | market%%=%d | journal=%s%n",
                cfg.symbols(), cfg.cancelPercent(), cfg.marketOrderPercent(),
                cfg.journalPath() == null ? "in-memory" : cfg.journalPath());
        System.out.println("-----------------------------------------------------------------");
        System.out.printf("Elapsed:  %.2f ms%n", elapsedMs);
        System.out.printf("Orders:   %,d processed (%,.0f orders/sec)%n", result.ordersProcessed(), ordersPerSec);
        System.out.printf("Trades:   %,d executed  (%,.0f trades/sec)%n", result.tradesExecuted(), tradesPerSec);
        System.out.printf("Cancels:  %,d succeeded / %,d attempted%n", result.cancelsSucceeded(), result.cancelAttempts());
        System.out.printf("Ledger:   %,d entries   (%,.0f entries/sec)%n", result.ledgerEntries(), entriesPerSec);
        System.out.println("-----------------------------------------------------------------");
        System.out.printf("Latency:  min=%s | p50=%s | p95=%s | p99=%s | p99.9=%s | max=%s%n",
                formatMicros(result.minLatencyNanos()),
                formatMicros(result.p50LatencyNanos()),
                formatMicros(result.p95LatencyNanos()),
                formatMicros(result.p99LatencyNanos()),
                formatMicros(result.p999LatencyNanos()),
                formatMicros(result.maxLatencyNanos()));
        System.out.println("-----------------------------------------------------------------");
        System.out.printf("Audit:    invariants=%s | supplyConserved=%s | replayMatched=%s (%.2f ms)%n",
                result.invariantsValid() ? "PASS" : "FAIL",
                result.supplyConserved() ? "PASS" : "FAIL",
                result.replayMatched() ? "PASS" : "FAIL",
                result.replayDurationNanos() / 1_000_000.0);

        if (!result.topOfBookSnapshots().isEmpty()) {
            System.out.println("-----------------------------------------------------------------");
            System.out.println("Final Top-of-Book Snapshots (up to 5 levels/side):");
            for (OrderBookSnapshot snap : result.topOfBookSnapshots()) {
                printSnapshot(snap);
            }
        }
        System.out.println("=================================================================");
    }

    private static void printSnapshot(OrderBookSnapshot snap) {
        String bestBid = snap.bestBid().isPresent() ? Long.toString(snap.bestBid().getAsLong()) : "-";
        String bestAsk = snap.bestAsk().isPresent() ? Long.toString(snap.bestAsk().getAsLong()) : "-";
        String spread = snap.spreadTicks().isPresent() ? Long.toString(snap.spreadTicks().getAsLong()) : "-";
        System.out.printf("  [%s] resting=%d | bestBid=%s | bestAsk=%s | spread=%s%n",
                snap.symbol(), snap.totalOrderCount(), bestBid, bestAsk, spread);
        System.out.println("    Asks (price x qty [orders]): " + formatLevels(snap.asks()));
        System.out.println("    Bids (price x qty [orders]): " + formatLevels(snap.bids()));
    }

    private static String formatLevels(List<PriceLevelSnapshot> levels) {
        if (levels.isEmpty()) {
            return "(empty)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < levels.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            PriceLevelSnapshot lvl = levels.get(i);
            sb.append(lvl.priceTicks()).append('x').append(lvl.totalQuantity())
                    .append('[').append(lvl.orderCount()).append(']');
        }
        return sb.toString();
    }

    private static long percentile(long[] sorted, double p) {
        int index = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }

    private static String formatMicros(long nanos) {
        return String.format(Locale.ROOT, "%.2f us", nanos / 1_000.0);
    }

    private static List<String> parseSymbols(String csv) {
        List<String> symbols = new ArrayList<>();
        for (String token : csv.split(",")) {
            String trimmed = token.trim().toUpperCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                symbols.add(trimmed);
            }
        }
        return symbols;
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for option: " + flag);
        }
        return args[index];
    }

    private static String promptText(Scanner scanner, String label, String defaultValue) {
        System.out.printf("%s [%s]: ", label, defaultValue);
        String line = scanner.nextLine().trim();
        return line.isEmpty() ? defaultValue : line;
    }

    private static int promptInt(Scanner scanner, String label, int defaultValue) {
        String raw = promptText(scanner, label, Integer.toString(defaultValue));
        return Integer.parseInt(raw);
    }

    private static long promptLong(Scanner scanner, String label, long defaultValue) {
        String raw = promptText(scanner, label, Long.toString(defaultValue));
        return Long.parseLong(raw);
    }

    private static void printUsage() {
        System.out.println("""
                Usage: SimulationMain [options]
                  -i, --interactive       Launch interactive command-line mode
                      --threads <n>       Concurrent worker threads (default: available processors, min 2)
                      --orders <n>        Total benchmark orders (default: 20000)
                      --warmup <n>        Warmup orders discarded before timing (default: 2000)
                      --accounts <n>      Number of trading accounts (default: 16)
                      --cancel-percent <n> Probability (0-100) to cancel a resting order (default: 15)
                      --market-percent <n> Probability (0-100) of MARKET vs LIMIT order (default: 10)
                      --stripes <pow2>    Symbol lock stripe count (default: 64)
                      --symbols <a,b,...> Comma-separated instrument symbols (default: AAPL,MSFT,GOOG,BTC)
                      --journal <path>    Optional local append-only journal file path for disk replay
                  -h, --help              Show this help message""");
    }
}
