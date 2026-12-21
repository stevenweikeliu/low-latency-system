package com.vampireteeth.trading;

import net.openhft.affinity.AffinityStrategies;
import net.openhft.affinity.AffinityThreadFactory;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;

import static com.vampireteeth.trading.OrderBook.ticks;

/**
 * End-to-end matching-engine benchmark publishing a synthetic mixed order feed: roughly
 * 70% NEW, 15% CANCEL, and 15% MODIFY. Cancel/modify events target previously issued NEW
 * order ids; half of the modifies keep the target's resting price/side to exercise the
 * in-place/tail branches, and the rest exercise cancel-and-rematch.
 */
// @BenchmarkMode({Mode.AverageTime, Mode.SampleTime})
// @OutputTimeUnit(TimeUnit.NANOSECONDS)
// @Warmup(iterations = 5, time = 1, timeUnit = TimeUnit.SECONDS)
// @Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
// @Fork(value = 1, jvmArgs = {"-XX:+UseZGC", "-XX:+AlwaysPreTouch"})
@State(Scope.Thread)
public class MatchingEngineBenchmark {

    private static final int BATCH_SIZE = 1_000_000;
    private static final int CANCEL_PERCENT = 15;
    private static final int MODIFY_PERCENT = 15;
    private static final int ACTIVE_ORDER_WINDOW = 64;
    private static final Path LOG_DIRECTORY = Path.of("logs");
    private static final String JOURNAL_FILE_PREFIX = "trading-event.bin";
    private static final long JOURNAL_MAX_FILE_SIZE_BYTES = 1L << 27; // 128 MB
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
    private int[] actions = new int[BATCH_SIZE];
    private long[] orderIds = new long[BATCH_SIZE];
    private int[] priceTicksIndex = new int[BATCH_SIZE];
    private int[] symbols;
    private double[] priceMeans;
    private double[] stdDevs;
    private long minTick = 0L;

    @Setup(Level.Trial)
    public void setup(Blackhole bh) throws Exception {
        clientIds = new int[]{100, 200, 300, 400}; // must be of size of power of 2
        sides = new int[]{Side.BUY, Side.SELL}; // must be of size of power of 2
        symbols = new int[]{0,1,2,3,4,5,6,7}; // must be of size of power of 2
        priceMeans = new double[] {200.00, 220.00, 195.00, 155.00, 160.00, 202.00, 220.00, 175.00}; // priceMean for each symbol
        stdDevs = new double[] {.20, .25, .30, .20, .15, .35, .20, .15}; // stdDev for each symbol
        rand = ThreadLocalRandom.current();
        seq = 1000L;

        var ringBufferSize = 1 << (32 - Integer.numberOfLeadingZeros(BATCH_SIZE-1));
            Files.createDirectories(LOG_DIRECTORY);
            var loggingThreadFactory = new AffinityThreadFactory(
                    "benchmark-logging",
                    true,
                    AffinityStrategies.SAME_SOCKET,
                    AffinityStrategies.DIFFERENT_CORE);
            var journaler = new MemoryMappedFileJournaler(
                    LOG_DIRECTORY,
                    JOURNAL_FILE_PREFIX,
                    JOURNAL_MAX_FILE_SIZE_BYTES,
                    loggingThreadFactory);
            var logger = new ZeroAllocationTradeLogger(loggingThreadFactory, journaler);
            engine = new MatchingEngine(ringBufferSize, (event, sequence, endOfBatch) -> { }, logger);

        long[] openOrderIds = new long[BATCH_SIZE];
        int openCount = 0;
        // Pick cancel/modify targets from the most recent issued orders: old ids are usually
        // already filled, while a recent-window mix still exercises successful cancels and modifies.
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

            int roll = rand.nextInt(100);
            int action;
            long orderId;
            if (openCount > 0 && roll < CANCEL_PERCENT) {
                action = OrderAction.CANCEL;
                int openIdx = pickOpenIndex(rand, openCount);
                orderId = openOrderIds[openIdx];
                openOrderIds[openIdx] = openOrderIds[--openCount];
            } else if (openCount > 0 && roll < CANCEL_PERCENT + MODIFY_PERCENT) {
                action = OrderAction.MODIFY;
                int openIdx = pickOpenIndex(rand, openCount);
                orderId = openOrderIds[openIdx];
                // Half the modifies keep the resting price/side so both the in-place/tail
                // branches and the cancel-and-rematch branch are exercised.
                if ((rand.nextInt() & 1) == 0) {
                    int targetIdx = (int) orderId;
                    sideIdxes[i] = sideIdxes[targetIdx];
                    prices[i] = prices[targetIdx];
                    priceTicks[i] = priceTicks[targetIdx];
                    if (quantities[i] == quantities[targetIdx]) {
                        quantities[i] = quantities[i] == 199 ? 198 : quantities[i] + 1;
                    }
                }
            } else {
                action = OrderAction.NEW;
                orderId = i;
                openOrderIds[openCount++] = orderId;
            }
            actions[i] = action;
            orderIds[i] = orderId;
        }

        for (int i = 0; i < BATCH_SIZE; i++) {
            priceTicksIndex[i] = (int)(priceTicks[i] - minTick);
        }
        engine.start();
    }

    private static int pickOpenIndex(Random rand, int openCount) {
        int windowStart = Math.max(0, openCount - ACTIVE_ORDER_WINDOW);
        return windowStart + rand.nextInt(openCount - windowStart);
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
        for (int i = 0; i < BATCH_SIZE; i++) {
            int clientId = clientIds[clientIdIdxes[i]];
            int side = sides[sideIdxes[i]];
            int symbol = symbols[symbolsIdxes[i]];
            long r = engine.publishOrder(orderIds[i], clientId, symbol, priceTicks[i], quantities[i], side, actions[i]);
            bh.consume(r);
        }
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