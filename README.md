# Concurrent Order Matching & Ledger Engine

[![CI](https://github.com/AKASH1904-PANDEY/concurrent-order-matching-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/AKASH1904-PANDEY/concurrent-order-matching-engine/actions/workflows/ci.yml)

A low-latency, pure **Java 17** limit order book, concurrent multi-symbol matching engine, and append-only double-entry ledger with deterministic replay — built with zero heavy frameworks (no Spring Boot).

## Key Engineering Highlights

- **Strict Price-Time Priority (FIFO):** Per-symbol `OrderBook` orders bids descending (`TreeMap` reversed) and asks ascending (`TreeMap`). Each price level uses a `LinkedHashMap<Long, Order>` + maintained `totalQuantity` for **O(1) cancellation**, **O(1) depth tracking**, and **in-place head updates on partial fills without losing FIFO priority**.
- **Exchange Execution Controls:** Supports `TimeInForce` (`GTC`, `IOC`, and atomic all-or-nothing `FOK`), configurable `SelfTradePreventionPolicy` (`NONE`, `CANCEL_RESTING`, `CANCEL_INCOMING`, `CANCEL_BOTH`), and cancel/replace `amendOrder(...)` (size reductions keep FIFO priority; price changes or size increases lose priority and may cross).
- **Zero Floating-Point Arithmetic:** All prices, quantities, notional values, and balances use integer `long` minor units/ticks with overflow-safe `Math.multiplyExact`, `Math.addExact`, and `Math.negateExact`.
- **Deadlock-Free Concurrency:** `MatchingEngine` uses power-of-two striped `ReentrantLock[]` keyed by instrument symbol (default 64 stripes), `ConcurrentHashMap` registries, `AtomicLong` ID/metric counters, and a daemon-threaded `ExecutorService`. Lock acquisition follows a strict DAG (`StripeLock -> LedgerLock`), making deadlocks impossible.
- **Balanced Double-Entry Ledger:** Every deposit debits `SYSTEM_TREASURY` and credits the target account; every matched trade atomically posts 4 balanced legs (buyer cash debit, seller cash credit, seller asset debit, buyer asset credit). Global signed sums equal `0` for every asset under concurrency.
- **Deterministic Replay & Journaling:** Append-only in-memory journal plus optional pipe-delimited local file journal (`entryId|tradeId|accountId|asset|direction|amount|timestampNanos`) with full replay verification via `DoubleEntryLedger.replay(...)` and `DoubleEntryLedger.replayFromJournal(Path)`.
- **Immutable Domain Models:** `Order`, `Trade`, `LedgerEntry`, `MatchResult`, `OrderBookSnapshot`, `ExecutionReport`, and `LedgerInvariantReport` are implemented as Java 17 `record` types with strict compact-constructor validation.

## Architecture

```mermaid
flowchart LR
    T1["Client / Worker Thread 1"] --> ME
    T2["Client / Worker Thread N"] --> ME

    subgraph ME["MatchingEngine (engine)"]
        IDX["ConcurrentHashMap orderSymbolIndex & orderHistory"]
        SEQ["AtomicLong IDs & Counters"]
        POOL["ExecutorService (Async API)"]
        STR["Striped ReentrantLock[] (64 stripes by symbol)"]
    end

    STR --> OB1["OrderBook: AAPL\nBids TreeMap (desc) / Asks TreeMap (asc)\nLinkedHashMap FIFO per price level"]
    STR --> OB2["OrderBook: MSFT / GOOG / BTC"]

    OB1 -->|"MatchResult (Trades)"| LED
    OB2 -->|"MatchResult (Trades)"| LED

    subgraph LED["DoubleEntryLedger (ledger)"]
        LL["Leaf ReentrantLock"]
        BAL["Account-Asset Balance Map"]
        JRN["Append-Only Journal (Memory + Optional File)"]
        AUD["Invariant Auditor & Deterministic Replay"]
    end
```

### Lock Ordering Guarantee

Every operation acquires locks strictly in one direction:

1. **Outer:** At most **one** symbol stripe lock (`stripeLocks[(symbol.hashCode() & 0x7fffffff) & stripeMask]`).
2. **Inner (leaf):** `DoubleEntryLedger`'s internal `ReentrantLock` — never acquires any external or symbol lock.

This ensures high parallelism across symbols while preserving single-symbol FIFO ordering and eliminating lock-order inversions.

## Project Structure

```text
.github/workflows/ci.yml                # GitHub Actions CI (JDK 17 on Ubuntu & Windows)
src/
├── main/
│   ├── java/com/matchingengine/
│   │   ├── model/
│   │   │   ├── Order.java                      # Immutable order record & state transitions
│   │   │   ├── OrderSide.java                  # BUY / SELL enum
│   │   │   ├── OrderType.java                  # LIMIT / MARKET enum
│   │   │   ├── OrderStatus.java                # NEW, PARTIALLY_FILLED, FILLED, CANCELLED, REJECTED
│   │   │   ├── TimeInForce.java                # GTC, IOC, FOK enum
│   │   │   ├── SelfTradePreventionPolicy.java  # NONE, CANCEL_RESTING, CANCEL_INCOMING, CANCEL_BOTH
│   │   │   ├── Trade.java                      # Immutable matched trade + overflow-safe notionalTicks()
│   │   │   └── LedgerEntry.java                # Immutable DEBIT / CREDIT posting leg
│   │   ├── orderbook/
│   │   │   ├── OrderBook.java                  # Price-time priority book, STP, TIF, amend, snapshots
│   │   │   ├── MatchResult.java                # Immutable submission outcome
│   │   │   └── OrderBookSnapshot.java          # Immutable L2 depth snapshot
│   │   ├── ledger/
│   │   │   ├── DoubleEntryLedger.java          # Thread-safe ledger, journal persistence, replay
│   │   │   └── LedgerInvariantReport.java
│   │   ├── engine/
│   │   │   ├── MatchingEngine.java             # Striped-lock concurrent engine + async ExecutorService
│   │   │   └── ExecutionReport.java            # Order result, trades, postings, latencyNanos
│   │   └── cli/
│   │       └── SimulationMain.java             # Interactive CLI & benchmark harness
│   └── resources/
│       └── logback.xml                         # Lightweight console logging
└── test/
    └── java/com/matchingengine/
        ├── model/                              # OrderTest, TradeTest, LedgerEntryTest
        ├── orderbook/                          # OrderBookTest, OrderBookAdvancedTest
        ├── ledger/                             # DoubleEntryLedgerTest (unit, replay, concurrency)
        ├── engine/                             # MatchingEngineConcurrencyTest, MatchingEngineAdvancedTest
        └── cli/                                # SimulationMainTest
```

## Tech Stack

- **Language:** Java 17 (compiles cleanly with `--release 17` and `-Xlint:all`)
- **Build:** Apache Maven 3.9+
- **Concurrency:** `java.util.concurrent` (`ReentrantLock`, `ConcurrentHashMap`, `ExecutorService`, `AtomicLong`)
- **Logging:** SLF4J 2.0 + Logback Classic 1.5
- **Testing:** JUnit 5 (Jupiter 5.10)

## Getting Started (Windows PowerShell)

### Prerequisites
- JDK 17+ (`java -version`)
- Apache Maven 3.9+ (`mvn -version`)

### Build & Run Tests

```powershell
mvn clean test
```

*(If `mvn` is not on your `PATH`, invoke your local Maven binary path directly, e.g. `& "<path-to-maven>\bin\mvn.cmd" clean test`.)*

### Run the Benchmark Harness

Default benchmark (in-memory ledger, multi-threaded, with warmup + audit + replay check):

```powershell
mvn -q compile exec:java "-Dexec.args=--threads 8 --orders 50000 --warmup 5000 --symbols AAPL,MSFT,GOOG,BTC --accounts 16 --cancel-percent 15 --market-percent 10"
```

Persist and replay from a local append-only journal file:

```powershell
mvn -q compile exec:java "-Dexec.args=--threads 8 --orders 20000 --journal logs/session.journal"
```

### Run Interactive CLI Mode

Submit limit/market orders, cancel by ID, inspect L2 snapshots, check account balances, and run invariant/replay audits interactively:

```powershell
mvn -q compile exec:java "-Dexec.args=--interactive"
```

Show all CLI flags:

```powershell
mvn -q compile exec:java "-Dexec.args=--help"
```

## Sample Benchmark Output

Measured locally on Windows 11 (Java 21.0.2 running bytecode compiled with `--release 17`, in-memory ledger, 8 worker threads, 4 symbols, 5,000 warmup orders):

```text
=================================================================
  Concurrent Order Matching & Ledger Engine - Benchmark Summary  
=================================================================
Config:   threads=8 | orders=50000 | warmup=5000 | accounts=16 | stripes=64
Symbols:  [AAPL, MSFT, GOOG, BTC] | cancel%=15 | market%=10 | journal=in-memory
-----------------------------------------------------------------
Elapsed:  278.82 ms
Orders:   50,000 processed (179,329 orders/sec)
Trades:   41,350 executed  (148,305 trades/sec)
Cancels:  1,590 succeeded / 7,486 attempted
Ledger:   165,560 entries   (593,795 entries/sec)
-----------------------------------------------------------------
Latency:  min=0.40 us | p50=9.10 us | p95=127.80 us | p99=230.80 us | p99.9=2364.20 us | max=8930.90 us
-----------------------------------------------------------------
Audit:    invariants=PASS | supplyConserved=PASS | replayMatched=PASS (59.58 ms)
-----------------------------------------------------------------
Final Top-of-Book Snapshots (up to 5 levels/side):
  [AAPL] resting=1399 | bestBid=10061 | bestAsk=10078 | spread=17
    Asks (price x qty [orders]): 10078x8[1], 10081x4[2], 10082x49[2], 10083x148[12], 10084x425[33]
    Bids (price x qty [orders]): 10061x5[1], 10043x25[1], 10040x5[2], 10035x9[1], 10032x22[2]
  [MSFT] resting=1362 | bestBid=10033 | bestAsk=10059 | spread=26
    Asks (price x qty [orders]): 10059x5[1], 10072x12[1], 10075x2[1], 10076x22[1], 10078x7[1]
    Bids (price x qty [orders]): 10033x2[1], 10032x25[2], 10031x24[1], 10030x18[1], 10029x18[1]
  [GOOG] resting=1312 | bestBid=10047 | bestAsk=10048 | spread=1
    Asks (price x qty [orders]): 10048x4[1], 10056x8[1], 10066x16[1], 10068x11[1], 10069x10[1]
    Bids (price x qty [orders]): 10047x3[1], 10037x2[1], 10031x8[1], 10028x1[1], 10026x12[1]
  [BTC] resting=1246 | bestBid=10044 | bestAsk=10056 | spread=12
    Asks (price x qty [orders]): 10056x8[1], 10063x12[1], 10064x25[2], 10067x8[1], 10069x42[2]
    Bids (price x qty [orders]): 10044x1[1], 10037x9[1], 10022x3[1], 10018x5[1], 10015x7[1]
=================================================================
```

## Design Notes & Possible Extensions

- **Pre-trade risk checks:** Accounts may hold signed balances in `DoubleEntryLedger` so concurrent matching and settlement always prove exact conservation of funds; buying-power reservation and short-sale limits belong in an upstream risk gateway.
- **Further latency optimizations:** Replace lock-based contention with single-writer ring-buffer sharding (e.g., LMAX Disruptor pattern), primitive-keyed collections to reduce boxing, JMH microbenchmarks, and an async binary WAL with batched `fsync` for durable microsecond settlement.
