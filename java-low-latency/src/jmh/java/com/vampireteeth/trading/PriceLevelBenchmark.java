package com.vampireteeth.trading;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;

/**
 * JMH microbenchmarks for {@link PriceLevel}, the heap-backed FIFO queue that holds the resting
 * orders of a single price on one side of the book.
 *
 * The measured methods are the ones the matching loop touches per fill: the {@code peekHead*}
 * reads, {@code updateHeadQuantity} (partial fill and full fill), {@code removeHead},
 * {@code addOrder} (residual rests), {@code reset} (level recycling), plus the steady-state
 * "fill the head, rest the residual" cycle and a "snapshot the head" composite.
 *
 * Mutating benchmarks run against {@link DrainingLevel}, whose {@code Level.Invocation} setup
 * rebuilds an identical level before every measured call, so each call starts from the same
 * state (setup time is excluded from the measurement). Read-only benchmarks use
 * {@link PrefilledLevel}, filled once per iteration.
 *
 * Caveat: for sub-10 ns operations, Invocation-level setup perturbs caches, branch predictors
 * and the measurement loop, so the isolated mutator scores are upper bounds, good for comparing
 * mutators with each other. {@link #fillHeadThenRestResidual(PrefilledLevel)} runs against
 * iteration-level setup with no per-op reset and is the figure to quote as the steady-state
 * enqueue+dequeue cost of the matching loop.
 *
 * Run with {@code ./gradlew jmh} (benchmark modes, profilers and JVM args come from
 * build.gradle.kts) or directly, e.g.
 * {@code java -jar build/libs/java-low-latency-0.0.1-SNAPSHOT-jmh.jar PriceLevelBenchmark -wi 2 -i 3 -f 1}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class PriceLevelBenchmark {

    private static final long PRICE_TICKS = OrderBook.ticks(200.00);
    private static final long CLIENT_ID = 42L;
    private static final long ORDER_QTY = 100L;

    /**
     * Orders pre-loaded before a measured call. Must stay well below {@link PriceLevel}'s
     * 512-slot capacity; {@link #fill(PriceLevel)} fails loudly if an append is rejected.
     */
    private static final int PRE_FILL = 128;

    /** Id used by measured appends; never collides with the 1..PRE_FILL pre-filled range. */
    private static final long NEXT_ORDER_ID = PRE_FILL + 1L;

    private static void fill(PriceLevel level) {
        level.reset(PRICE_TICKS);
        for (long orderId = 1L; orderId <= PRE_FILL; orderId++) {
            if (!level.addOrder(orderId, ORDER_QTY, CLIENT_ID)) {
                throw new IllegalStateException(
                        "PriceLevel rejected order " + orderId + "; PRE_FILL=" + PRE_FILL
                                + " exceeds the level capacity");
            }
        }
    }

    /** Pre-filled level for benchmarks that read it but never mutate it. */
    @State(Scope.Thread)
    public static class PrefilledLevel {
        final PriceLevel level = new PriceLevel();

        @Setup(Level.Iteration)
        public void setUp() {
            fill(level);
        }
    }

    /** Level rebuilt before every invocation for benchmarks that mutate it. */
    @State(Scope.Thread)
    public static class DrainingLevel {
        final PriceLevel level = new PriceLevel();

        @Setup(Level.Invocation)
        public void setUp() {
            fill(level);
        }
    }

    // ─── Head reads (matching loop, per fill) ─────────────────────────────

    @Benchmark
    public long peekHeadOrderId(PrefilledLevel s) {
        return s.level.peekHeadOrderId();
    }

    @Benchmark
    public long peekHeadQuantity(PrefilledLevel s) {
        return s.level.peekHeadQuantity();
    }

    @Benchmark
    public long peekHeadClientId(PrefilledLevel s) {
        return s.level.peekHeadClientId();
    }

    /** All state the matcher reads from a resting order in one go. */
    @Benchmark
    public void peekHeadSnapshot(PrefilledLevel s, Blackhole bh) {
        var level = s.level;
        bh.consume(level.getPriceTicks());
        bh.consume(level.peekHeadOrderId());
        bh.consume(level.peekHeadQuantity());
        bh.consume(level.peekHeadClientId());
        bh.consume(level.getOrderCount());
        bh.consume(level.getTotalVolume());
        bh.consume(level.isEmpty());
    }

    // ─── Mutations ────────────────────────────────────────────────────────

    /** Append a new order to the tail (FIFO enqueue). */
    @Benchmark
    public boolean addOrder(DrainingLevel s) {
        return s.level.addOrder(NEXT_ORDER_ID, ORDER_QTY, CLIENT_ID);
    }

    /** Reduce the head order's quantity; the order stays at the head. */
    @Benchmark
    public void updateHeadQuantityPartialFill(DrainingLevel s) {
        s.level.updateHeadQuantity(ORDER_QTY / 2);
    }

    /** Consume the head order completely: writes qty 0 and dequeues it. */
    @Benchmark
    public void updateHeadQuantityFullFill(DrainingLevel s) {
        s.level.updateHeadQuantity(0L);
    }

    /** Dequeue the head order without touching its quantity. */
    @Benchmark
    public void removeHead(DrainingLevel s) {
        s.level.removeHead();
    }

    /** Recycle a level back into the book's pool. */
    @Benchmark
    public void reset(DrainingLevel s) {
        s.level.reset(PRICE_TICKS);
    }

    // ─── Steady state ─────────────────────────────────────────────────────

    /**
     * The matching engine's steady state at a busy price: a taker fills the head order and the
     * residual is appended at the tail, so queue depth stays constant and the ring wraps.
     */
    @Benchmark
    public long fillHeadThenRestResidual(PrefilledLevel s) {
        var level = s.level;
        level.updateHeadQuantity(0L);
        return level.addOrder(NEXT_ORDER_ID, ORDER_QTY, CLIENT_ID) ? 1L : 0L;
    }
}
