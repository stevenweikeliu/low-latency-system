package com.vampireteeth.trading;

import com.lmax.disruptor.EventHandler;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

import static com.vampireteeth.trading.OrderBook.ticks;

/**
 * JMH Skeleton for Low-Latency Benchmarking
 * Save in: src/jmh/java/com/example/benchmark/LowLatencyBenchmark.java
 */
// @BenchmarkMode({Mode.AverageTime, Mode.SampleTime})
// @OutputTimeUnit(TimeUnit.NANOSECONDS)
// @Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
// @Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
// @Fork(value = 1, jvmArgs = {"-XX:+UseZGC", "-XX:+AlwaysPreTouch"})
@State(Scope.Thread)
public class MatchingEngineBenchmark {

    class BlackholeTradeHandler implements EventHandler<TradeEvent> {

        private final Blackhole bh;

        public BlackholeTradeHandler(Blackhole bh) {
            this.bh = bh;
        }

        @Override
        public void onEvent(TradeEvent event, long seq, boolean eob) throws Exception {
            bh.consume(event);
        }
    }

    private static final int BATCH_SIZE = 1_000_000;
    // Benchmark state variables (prevents constant folding by JIT)
    private long seq;
    private long priceMicros;
    private MatchingEngine engine;
    private Random rand;
    private int[] clientIds;
    private int[] clientIdIdxes = new int[BATCH_SIZE];
    private int[] sides;
    private int[] sideIdxes = new int[BATCH_SIZE];
    private int[] symbolsIdxes = new int[BATCH_SIZE];
    private int[] quantities = new int[BATCH_SIZE];
    private double[] prices = new double[BATCH_SIZE];
    private long[] priceTicks = new long[BATCH_SIZE];
    private int[] priceTicksIndex = new int[BATCH_SIZE];
    private int[] symbols;
    private double[] priceMeans;
    private double[] stdDevs;
    private long minTick = 0L;

    @Setup(Level.Trial)
    public void setup(Blackhole bh) throws Exception {
        clientIds = new int[]{100, 200, 300, 400}; // must be of size of power of 2
        sides = new int[]{0,1}; // must be of size of power of 2
        symbols = new int[]{0,1,2,3,4,5,6,7}; // must be of size of power of 2
        priceMeans = new double[] {200.00, 220.00, 195.00, 155.00, 160.00, 202.00, 220.00, 175.00}; // priceMean for each symbol
        stdDevs = new double[] {.20, .25, .30, .20, .15, .35, .20, .15}; // stdDev for each symbol
        rand = ThreadLocalRandom.current();
        seq = 1000L;

        var ringBufferSize = 1 << (32 - Integer.numberOfLeadingZeros(BATCH_SIZE-1));
            engine = new MatchingEngine(ringBufferSize, ringBufferSize, new BlackholeTradeHandler(bh));

        for (int i = 0; i < BATCH_SIZE; i++) {
            int clientIdx = rand.nextInt() & (clientIds.length - 1);
            int sideIdx = rand.nextInt() & (sides.length - 1);
            int symbolIdx = rand.nextInt() & (symbols.length - 1);

            var priceMean = priceMeans[symbolIdx];
            var priceStdDev = stdDevs[symbolIdx];
            var minPriceTick = ticks(priceMean - 6 * priceStdDev);
            engine.setUpOrderBook(symbols[symbolIdx], minPriceTick);

            clientIdIdxes[i] = clientIdx;
            sideIdxes[i] = sideIdx;
            symbolsIdxes[i] = symbolIdx;
            double price = rand.nextGaussian(priceMean, priceStdDev);
            int quantity = rand.nextInt(50, 200);
            quantities[i] = quantity;
            prices[i] = price;
            priceTicks[i] = ticks(price);
            minTick = Math.min(minTick, priceTicks[i]);
        }

        for (int i = 0; i < BATCH_SIZE; i++) {
            priceTicksIndex[i] = (int)(priceTicks[i] - minTick);
        }
        engine.start();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        // Clean up resources (e.g., closing ring buffers, sockets, off-heap buffers)
        if (engine != null) {
            engine.shutDown();
        }
    }

    @Benchmark
    @OperationsPerInvocation(value = BATCH_SIZE)
    public void testOrder(Blackhole bh) {
        runOrder(bh);
    }

    // Hotpath method being benchmarked
    private void runOrder(Blackhole bh) {
        long start = System.nanoTime();
        for (int i = 0; i < BATCH_SIZE; i++) {
            int clientId = clientIds[clientIdIdxes[i]];
            int side = sides[sideIdxes[i]];
            int symbol = symbols[symbolsIdxes[i]];
            engine.publishOrder(i, clientId, symbol, priceTicks[i], quantities[i], side, 0);  // SELL 100 @ 200.02
        }
        long elapsed = System.nanoTime() - start;
        System.out.println("Raw Latency per order: " + (elapsed / (double)BATCH_SIZE));
    }

    /**
     * Main method to execute benchmark directly from IDE or CLI
     */
    public static void main(String[] args) throws RunnerException {
        Options opt = new OptionsBuilder()
                .include(MatchingEngineBenchmark.class.getName())
                .addProfiler("gc") // Profile GC allocations per operation
                .build();

        new Runner(opt).run();
    }
}