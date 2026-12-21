package com.vampireteeth.trading;

import com.lmax.disruptor.EventHandler;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.infra.Blackhole;

/**
 * End-to-end matching benchmark: publishes the deterministic 40% NEW / 30% CANCEL / 30%
 * MODIFY feed and waits until every event in the batch has passed through matching and the
 * completion handler.
 *
 * <p>Unlike {@link MatchingEngineBenchmark}, the ring buffer is kept small so producer
 * backpressure reflects matching speed, the logger is a no-op, and the engine/books are fresh
 * for every JMH iteration. Order ids are offset per invocation so repeated invocations do not
 * collide while the iteration state is alive.
 */
@State(Scope.Thread)
public class MatchingEngineEndToEndBenchmark {

    private static final int BATCH_SIZE = 1_000_000;
    private static final MatchingOrderFeed FEED =
            new MatchingOrderFeed(MatchingOrderFeed.DEFAULT_SEED, BATCH_SIZE);
    private static final int RING_BUFFER_SIZE = 1 << 14;

    private MatchingEngine engine;
    private CompletionHandler completion;
    private long orderIdBase;

    @Setup(Level.Iteration)
    public void setup() throws Exception {
        completion = new CompletionHandler();
        orderIdBase = 0L;
        engine = new MatchingEngine(RING_BUFFER_SIZE, completion, NoOpTradeLogger.INSTANCE);
        for (int s = 0; s < FEED.symbols.length; s++) {
            engine.setUpOrderBook(FEED.symbols[s], FEED.minPriceTicksBySymbol[s]);
        }
        engine.start();
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
        if (engine != null) {
            engine.shutDown();
        }
    }

    @Benchmark
    @OperationsPerInvocation(value = BATCH_SIZE)
    public void endToEnd(Blackhole bh) {
        long base = orderIdBase;
        long target = completion.processed() + BATCH_SIZE;
        for (int i = 0; i < BATCH_SIZE; i++) {
            int clientId = FEED.clientIds[FEED.clientIdIdxes[i]];
            int side = FEED.sides[FEED.sideIdxes[i]];
            int symbol = FEED.symbols[FEED.symbolsIdxes[i]];
            long r = engine.publishOrder(
                    FEED.orderIds[i] + base,
                    clientId,
                    symbol,
                    FEED.priceTicks[i],
                    FEED.quantities[i],
                    side,
                    FEED.actions[i]);
            bh.consume(r);
        }
        orderIdBase = base + BATCH_SIZE;
        while (completion.processed() < target) {
            Thread.onSpinWait();
        }
    }

    private static final class CompletionHandler implements EventHandler<OrderEvent> {

        private volatile long processed;
        private long localProcessed;

        @Override
        public void onEvent(OrderEvent event, long sequence, boolean endOfBatch) {
            localProcessed++;
            processed = localProcessed;
        }

        long processed() {
            return processed;
        }
    }
}
