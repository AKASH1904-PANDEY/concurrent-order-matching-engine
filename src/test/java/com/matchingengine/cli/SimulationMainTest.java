package com.matchingengine.cli;

import com.matchingengine.cli.SimulationMain.BenchmarkResult;
import com.matchingengine.cli.SimulationMain.SimulationConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationMainTest {

    @Test
    void parsesFlagsAndValidatesConfig() {
        SimulationConfig config = SimulationMain.parseArgs(new String[]{
                "--threads", "4",
                "--orders", "1000",
                "--warmup", "100",
                "--accounts", "8",
                "--cancel-percent", "20",
                "--market-percent", "15",
                "--stripes", "16",
                "--symbols", "aapl, msft",
                "--journal", "logs/test.journal"
        });

        assertEquals(4, config.threads());
        assertEquals(1000, config.totalOrders());
        assertEquals(100, config.warmupOrders());
        assertEquals(8, config.accounts());
        assertEquals(20, config.cancelPercent());
        assertEquals(15, config.marketOrderPercent());
        assertEquals(16, config.stripes());
        assertEquals(List.of("AAPL", "MSFT"), config.symbols());
        assertEquals(Path.of("logs/test.journal"), config.journalPath());
        assertFalse(config.interactive());
        assertFalse(config.showHelp());

        assertTrue(SimulationMain.parseArgs(new String[]{"--help"}).showHelp());
        assertTrue(SimulationMain.parseArgs(new String[]{"-i"}).interactive());

        assertThrows(IllegalArgumentException.class, () -> SimulationMain.parseArgs(new String[]{"--unknown"}));
        assertThrows(IllegalArgumentException.class, () -> SimulationMain.parseArgs(new String[]{"--threads"}));
        assertThrows(IllegalArgumentException.class, () -> SimulationMain.parseArgs(new String[]{"--stripes", "3"}));
        assertThrows(IllegalArgumentException.class, () -> SimulationMain.parseArgs(new String[]{"--accounts", "1"}));
    }

    @Test
    void benchmarkExecutesWithFileJournalReplayAndConservation(@TempDir Path tempDir) throws Exception {
        Path journal = tempDir.resolve("bench.journal");
        SimulationConfig config = new SimulationConfig(
                4, 1_000, 100, 6, 15, 10, 16,
                List.of("AAPL", "MSFT"), journal, false, false
        );

        BenchmarkResult result = SimulationMain.runBenchmark(config);

        assertEquals(1_000L, result.ordersProcessed());
        assertTrue(result.tradesExecuted() > 0L);
        assertTrue(result.invariantsValid());
        assertTrue(result.supplyConserved());
        assertTrue(result.replayMatched());
        assertTrue(Files.exists(journal));
        assertTrue(result.minLatencyNanos() <= result.p50LatencyNanos());
        assertTrue(result.p50LatencyNanos() <= result.p95LatencyNanos());
        assertTrue(result.p95LatencyNanos() <= result.p99LatencyNanos());
        assertTrue(result.p99LatencyNanos() <= result.maxLatencyNanos());
    }
}
