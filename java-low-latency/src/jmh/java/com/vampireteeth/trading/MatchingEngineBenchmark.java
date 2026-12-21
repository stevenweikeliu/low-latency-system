package com.vampireteeth.trading;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Producer-side benchmark for {@link MatchingEngine#publishOrder}: publishes a deterministic
 * mixed order feed (roughly 40% NEW, 30% CANCEL, 30% MODIFY) into the ingress ring.
 *
 * <p>Uses a no-op logger and no user handler so the measurement is not polluted by journal
 * rotation or extra pinned spinner threads. Matching still runs asynchronously in the
 * background; see {@link MatchingEngineEndToEndBenchmark} for a benchmark that waits for
 * matching completion and includes ring backpressure.
 */
@State(Scope.Thread)
public class MatchingEngineBenchmark {

    private static final int BATCH_SIZE = 1_000_000;
    private static final MatchingOrderFeed FEED =
            new MatchingOrderFeed(MatchingOrderFeed.DEFAULT_SEED, BATCH_SIZE);
    private static final int RING_BUFFER_SIZE =
            1 << (32 - Integer.numberOfLeadingZeros(BATCH_SIZE - 1));

    private MatchingEngine engine;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        engine = new MatchingEngine(RING_BUFFER_SIZE, null, NoOpTradeLogger.INSTANCE);
        for (int s = 0; s < FEED.symbols.length; s++) {
            engine.setUpOrderBook(FEED.symbols[s], FEED.minPriceTicksBySymbol[s]);
        }
        engine.start();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (engine != null) {
            engine.shutDown();
        }
    }

    @Benchmark
    @OperationsPerInvocation(value = BATCH_SIZE)
    public void testOrder(Blackhole bh) {
        for (int i = 0; i < BATCH_SIZE; i++) {
            int clientId = FEED.clientIds[FEED.clientIdIdxes[i]];
            int side = FEED.sides[FEED.sideIdxes[i]];
            int symbol = FEED.symbols[FEED.symbolsIdxes[i]];
            long r = engine.publishOrder(
                    FEED.orderIds[i],
                    clientId,
                    symbol,
                    FEED.priceTicks[i],
                    FEED.quantities[i],
                    side,
                    FEED.actions[i]);
            bh.consume(r);
        }
    }

    /**
     * Main method to execute this benchmark directly from IDE or CLI.
     */
    public static void main(String[] args) throws RunnerException {
        Options opt = new OptionsBuilder()
                .include(MatchingEngineBenchmark.class.getName())
                .addProfiler("gc")
                .build();

        new Runner(opt).run();
    }
}
