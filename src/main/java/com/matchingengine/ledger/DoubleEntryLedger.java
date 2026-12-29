package com.matchingengine.ledger;

import com.matchingengine.model.LedgerEntry;
import com.matchingengine.model.LedgerEntry.EntryDirection;
import com.matchingengine.model.Trade;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, append-only double-entry ledger with deterministic replay and optional file journaling.
 *
 * <p>Every mutation appends a balanced set of {@link LedgerEntry} records whose signed sum
 * per asset equals zero:
 * <ul>
 *   <li>Deposits debit {@link #TREASURY_ACCOUNT} and credit the target account.</li>
 *   <li>Trades debit buyer cash / credit seller cash and debit seller asset / credit buyer asset.</li>
 * </ul>
 *
 * <p><strong>Lock ordering:</strong> {@code DoubleEntryLedger} is a leaf lock and never calls
 * back into external components or order-book locks, preventing deadlocks.
 *
 * <p><strong>Pre-trade risk note:</strong> Accounts may carry signed balances so matching
 * and settlement preserve strict mathematical conservation of funds under arbitrary
 * concurrent fills; margin/buying-power enforcement belongs upstream of the ledger.
 */
public final class DoubleEntryLedger implements AutoCloseable {

    /**
     * System contra-account debited on external deposits so global asset totals always sum to zero.
     */
    public static final String TREASURY_ACCOUNT = "SYSTEM_TREASURY";

    private static final String JOURNAL_DELIMITER = "|";
    private static final String JOURNAL_SPLIT_REGEX = "\\|";

    private final ReentrantLock lock = new ReentrantLock();
    private final List<LedgerEntry> journal = new ArrayList<>();
    private final Map<AccountAsset, Long> balances = new HashMap<>();
    private final Set<Long> settledTradeIds = new HashSet<>();
    private final Path journalPath;
    private final BufferedWriter journalWriter;
    private long nextEntryId = 1L;

    /**
     * Creates an in-memory append-only double-entry ledger.
     */
    public DoubleEntryLedger() {
        this.journalPath = null;
        this.journalWriter = null;
    }

    /**
     * Creates an append-only double-entry ledger that also appends each entry to {@code journalPath}.
     */
    public DoubleEntryLedger(Path journalPath) {
        Objects.requireNonNull(journalPath, "journalPath must not be null");
        this.journalPath = journalPath;
        try {
            Path parent = journalPath.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            this.journalWriter = Files.newBufferedWriter(
                    journalPath,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open ledger journal: " + journalPath, e);
        }
    }

    /**
     * Credits {@code accountId} with {@code amount} of {@code asset} using {@link #TREASURY_ACCOUNT}
     * as the balanced contra-account.
     */
    public List<LedgerEntry> deposit(String accountId, String asset, long amount, long timestampNanos) {
        requireValidToken(accountId, "accountId");
        requireValidToken(asset, "asset");
        if (TREASURY_ACCOUNT.equals(accountId)) {
            throw new IllegalArgumentException("Cannot deposit directly into " + TREASURY_ACCOUNT);
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("deposit amount must be positive: " + amount);
        }
        if (timestampNanos < 0) {
            throw new IllegalArgumentException("timestampNanos must be non-negative: " + timestampNanos);
        }

        lock.lock();
        try {
            long firstId = nextEntryId;
            List<LedgerEntry> entries = List.of(
                    LedgerEntry.debit(firstId, 0L, TREASURY_ACCOUNT, asset, amount, timestampNanos),
                    LedgerEntry.credit(Math.addExact(firstId, 1L), 0L, accountId, asset, amount, timestampNanos)
            );
            applyAtomicPosting(entries, 0L);
            return entries;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically posts the four balanced double-entry legs for a matched {@link Trade}:
     * buyer cash debit, seller cash credit, seller asset debit, and buyer asset credit.
     *
     * @throws IllegalStateException if {@code trade.tradeId()} has already been settled
     */
    public List<LedgerEntry> settleTrade(Trade trade, String quoteCurrency) {
        Objects.requireNonNull(trade, "trade must not be null");
        requireValidToken(quoteCurrency, "quoteCurrency");
        requireValidToken(trade.buyerAccountId(), "buyerAccountId");
        requireValidToken(trade.sellerAccountId(), "sellerAccountId");
        requireValidToken(trade.symbol(), "symbol");
        if (quoteCurrency.equals(trade.symbol())) {
            throw new IllegalArgumentException("quoteCurrency must differ from trade symbol: " + quoteCurrency);
        }

        long notional = trade.notionalTicks();
        long quantity = trade.quantity();
        long ts = trade.timestampNanos();

        lock.lock();
        try {
            if (settledTradeIds.contains(trade.tradeId())) {
                throw new IllegalStateException("Trade already settled in ledger: " + trade.tradeId());
            }

            long id = nextEntryId;
            List<LedgerEntry> entries = List.of(
                    LedgerEntry.debit(id, trade.tradeId(), trade.buyerAccountId(), quoteCurrency, notional, ts),
                    LedgerEntry.credit(Math.addExact(id, 1L), trade.tradeId(), trade.sellerAccountId(), quoteCurrency, notional, ts),
                    LedgerEntry.debit(Math.addExact(id, 2L), trade.tradeId(), trade.sellerAccountId(), trade.symbol(), quantity, ts),
                    LedgerEntry.credit(Math.addExact(id, 3L), trade.tradeId(), trade.buyerAccountId(), trade.symbol(), quantity, ts)
            );
            applyAtomicPosting(entries, trade.tradeId());
            return entries;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the current balance of {@code asset} for {@code accountId} (0 if never touched).
     */
    public long balanceOf(String accountId, String asset) {
        Objects.requireNonNull(accountId, "accountId must not be null");
        Objects.requireNonNull(asset, "asset must not be null");
        lock.lock();
        try {
            return balances.getOrDefault(new AccountAsset(accountId, asset), 0L);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns an immutable asset-to-balance snapshot for the given account.
     */
    public Map<String, Long> balancesForAccount(String accountId) {
        Objects.requireNonNull(accountId, "accountId must not be null");
        lock.lock();
        try {
            Map<String, Long> result = new TreeMap<>();
            for (Map.Entry<AccountAsset, Long> entry : balances.entrySet()) {
                if (entry.getKey().accountId().equals(accountId)) {
                    result.put(entry.getKey().asset(), entry.getValue());
                }
            }
            return Map.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns an immutable snapshot of the entire append-only ledger journal.
     */
    public List<LedgerEntry> journalSnapshot() {
        lock.lock();
        try {
            return List.copyOf(journal);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns all ledger entries recorded for {@code tradeId}.
     */
    public List<LedgerEntry> entriesForTrade(long tradeId) {
        lock.lock();
        try {
            List<LedgerEntry> matched = new ArrayList<>();
            for (LedgerEntry entry : journal) {
                if (entry.tradeId() == tradeId) {
                    matched.add(entry);
                }
            }
            return List.copyOf(matched);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the total number of appended ledger entries.
     */
    public long entryCount() {
        lock.lock();
        try {
            return journal.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the number of distinct settled trades.
     */
    public long settledTradeCount() {
        lock.lock();
        try {
            return settledTradeIds.size();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns the configured local journal file path, if enabled.
     */
    public Optional<Path> journalPath() {
        return Optional.ofNullable(journalPath);
    }

    /**
     * Independently replays the append-only journal and checks all double-entry invariants:
     * <ol>
     *   <li>Entry IDs are strictly contiguous starting from 1.</li>
     *   <li>Signed sum per asset across the full ledger is exactly {@code 0}.</li>
     *   <li>Signed sum per asset for every individual trade ({@code tradeId > 0}) is exactly {@code 0}.</li>
     *   <li>Replayed balances exactly match the live balance cache.</li>
     *   <li>Total user supply per asset equals {@code -balance(SYSTEM_TREASURY, asset)}.</li>
     * </ol>
     */
    public LedgerInvariantReport verifyInvariants() {
        lock.lock();
        try {
            List<String> violations = new ArrayList<>();
            Map<AccountAsset, Long> replayedBalances = new HashMap<>();
            Map<String, Long> netAssetDeltas = new TreeMap<>();
            Map<String, Long> userSupply = new TreeMap<>();
            Map<Long, Map<String, Long>> perTradeAssetDeltas = new HashMap<>();
            Set<Long> seenTradeIds = new HashSet<>();

            long expectedEntryId = 1L;
            for (LedgerEntry entry : journal) {
                if (entry.entryId() != expectedEntryId) {
                    violations.add("Non-contiguous entryId: expected " + expectedEntryId
                            + ", got " + entry.entryId());
                }
                expectedEntryId = entry.entryId() + 1L;

                long signed = entry.signedAmount();
                AccountAsset key = new AccountAsset(entry.accountId(), entry.asset());
                replayedBalances.merge(key, signed, Math::addExact);
                netAssetDeltas.merge(entry.asset(), signed, Math::addExact);

                if (!TREASURY_ACCOUNT.equals(entry.accountId())) {
                    userSupply.merge(entry.asset(), signed, Math::addExact);
                }

                if (entry.tradeId() > 0) {
                    seenTradeIds.add(entry.tradeId());
                    perTradeAssetDeltas
                            .computeIfAbsent(entry.tradeId(), ignored -> new HashMap<>())
                            .merge(entry.asset(), signed, Math::addExact);
                }
            }

            for (Map.Entry<String, Long> entry : netAssetDeltas.entrySet()) {
                if (entry.getValue() != 0L) {
                    violations.add("Unbalanced asset " + entry.getKey()
                            + ": net delta=" + entry.getValue());
                }
            }

            for (Map.Entry<Long, Map<String, Long>> tradeEntry : perTradeAssetDeltas.entrySet()) {
                for (Map.Entry<String, Long> assetDelta : tradeEntry.getValue().entrySet()) {
                    if (assetDelta.getValue() != 0L) {
                        violations.add("Unbalanced trade " + tradeEntry.getKey()
                                + " asset " + assetDelta.getKey()
                                + ": delta=" + assetDelta.getValue());
                    }
                }
            }

            for (Map.Entry<String, Long> supplyEntry : userSupply.entrySet()) {
                long treasuryBalance = replayedBalances.getOrDefault(
                        new AccountAsset(TREASURY_ACCOUNT, supplyEntry.getKey()), 0L);
                if (supplyEntry.getValue() != Math.negateExact(treasuryBalance)) {
                    violations.add("Supply mismatch for " + supplyEntry.getKey()
                            + ": userSupply=" + supplyEntry.getValue()
                            + ", treasuryBalance=" + treasuryBalance);
                }
            }

            if (!replayedBalances.equals(balances)) {
                violations.add("Live balance cache diverges from replayed append-only journal");
            }

            return new LedgerInvariantReport(
                    violations.isEmpty(),
                    journal.size(),
                    seenTradeIds.size(),
                    netAssetDeltas,
                    userSupply,
                    violations
            );
        } finally {
            lock.unlock();
        }
    }

    /**
     * Deterministically reconstructs an in-memory {@code DoubleEntryLedger} by replaying
     * an ordered sequence of {@link LedgerEntry} records.
     */
    public static DoubleEntryLedger replay(List<LedgerEntry> entries) {
        Objects.requireNonNull(entries, "entries must not be null");
        DoubleEntryLedger replayed = new DoubleEntryLedger();
        replayed.lock.lock();
        try {
            long expectedEntryId = 1L;
            for (LedgerEntry entry : entries) {
                Objects.requireNonNull(entry, "entry must not be null");
                if (entry.entryId() != expectedEntryId) {
                    throw new IllegalStateException(
                            "Replay expected entryId " + expectedEntryId + " but found " + entry.entryId());
                }
                AccountAsset key = new AccountAsset(entry.accountId(), entry.asset());
                long updatedBalance = Math.addExact(replayed.balances.getOrDefault(key, 0L), entry.signedAmount());
                replayed.balances.put(key, updatedBalance);
                replayed.journal.add(entry);
                if (entry.tradeId() > 0) {
                    replayed.settledTradeIds.add(entry.tradeId());
                }
                expectedEntryId = Math.addExact(expectedEntryId, 1L);
            }
            replayed.nextEntryId = expectedEntryId;

            LedgerInvariantReport report = replayed.verifyInvariants();
            if (!report.valid()) {
                throw new IllegalStateException("Replayed ledger failed invariant checks: " + report.violations());
            }
            return replayed;
        } finally {
            replayed.lock.unlock();
        }
    }

    /**
     * Deterministically reconstructs a {@code DoubleEntryLedger} from a local append-only journal file.
     */
    public static DoubleEntryLedger replayFromJournal(Path journalPath) {
        Objects.requireNonNull(journalPath, "journalPath must not be null");
        List<LedgerEntry> parsed = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(journalPath, StandardCharsets.UTF_8)) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                parsed.add(parseJournalLine(line, lineNumber));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read ledger journal: " + journalPath, e);
        }
        return replay(parsed);
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (journalWriter != null) {
                try {
                    journalWriter.flush();
                    journalWriter.close();
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to close ledger journal: " + journalPath, e);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private void applyAtomicPosting(List<LedgerEntry> entries, long tradeId) {
        // Compute and overflow-check net deltas before mutating in-memory state or disk journal.
        Map<AccountAsset, Long> deltas = new HashMap<>();
        for (LedgerEntry entry : entries) {
            AccountAsset key = new AccountAsset(entry.accountId(), entry.asset());
            deltas.merge(key, entry.signedAmount(), Math::addExact);
        }
        Map<AccountAsset, Long> updatedValues = new HashMap<>(deltas.size());
        for (Map.Entry<AccountAsset, Long> delta : deltas.entrySet()) {
            long current = balances.getOrDefault(delta.getKey(), 0L);
            updatedValues.put(delta.getKey(), Math.addExact(current, delta.getValue()));
        }

        if (journalWriter != null) {
            writeJournalBatch(entries);
        }

        balances.putAll(updatedValues);
        journal.addAll(entries);
        if (tradeId > 0) {
            settledTradeIds.add(tradeId);
        }
        nextEntryId = Math.addExact(nextEntryId, entries.size());
    }

    private void writeJournalBatch(List<LedgerEntry> entries) {
        try {
            for (LedgerEntry entry : entries) {
                journalWriter.write(formatJournalLine(entry));
                journalWriter.write('\n');
            }
            journalWriter.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to append entries to ledger journal: " + journalPath, e);
        }
    }

    private static String formatJournalLine(LedgerEntry entry) {
        return entry.entryId() + JOURNAL_DELIMITER
                + entry.tradeId() + JOURNAL_DELIMITER
                + entry.accountId() + JOURNAL_DELIMITER
                + entry.asset() + JOURNAL_DELIMITER
                + entry.direction().name() + JOURNAL_DELIMITER
                + entry.amount() + JOURNAL_DELIMITER
                + entry.timestampNanos();
    }

    private static LedgerEntry parseJournalLine(String line, int lineNumber) {
        String[] parts = line.split(JOURNAL_SPLIT_REGEX, -1);
        if (parts.length != 7) {
            throw new IllegalArgumentException(
                    "Malformed journal entry at line " + lineNumber + ": expected 7 fields, got " + parts.length);
        }
        try {
            return new LedgerEntry(
                    Long.parseLong(parts[0]),
                    Long.parseLong(parts[1]),
                    parts[2],
                    parts[3],
                    EntryDirection.valueOf(parts[4]),
                    Long.parseLong(parts[5]),
                    Long.parseLong(parts[6])
            );
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Malformed journal entry at line " + lineNumber + ": " + line, e);
        }
    }

    private static void requireValidToken(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        if (value.indexOf('|') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException(
                    fieldName + " contains reserved journal delimiter characters: " + value);
        }
    }

    private record AccountAsset(String accountId, String asset) {
    }
}
