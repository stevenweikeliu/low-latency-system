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
 * JMH benchmarks for the off-heap result storage of {@link OrderEvent}.
 *
 * Every matching result (result type, failure reason, resting order id/client id, filled
 * quantity, execution price) is read from and written to a native {@code MemorySegment}
 * allocated with {@code Arena.ofAuto()}, addressed as 16 slots of 64 bytes. These benchmarks
 * measure exactly that native access path:
 *
 * <ul>
 *   <li>readers: {@code resultType}, {@code failureReason}, {@code executedPriceTicks},
 *       {@code filledQty}, {@code restingOrderId}, {@code restingOrderClientId},
 *       {@code sellOrderId}, {@code buyOrderId};</li>
 *   <li>writers: {@code setExecutionResult} (full and partial fill), {@code setNewOrderResult},
 *       {@code setCancelled}, {@code setPriceRejectedResult},
 *       {@code setSelfTradeRejectedResult};</li>
 *   <li>{@code isCancelled} and {@code reset} (the per-event cycle around the native writes);</li>
 *   <li>two composites: the trade logger's per-result snapshot and a matcher write followed by
 *       the logger's read-back.</li>
 * </ul>
 *
 * State is prepared at iteration level and the writers always target the same slot (they write
 * at {@code resultCount}, which the benchmark does not increment), so no Invocation-level setup
 * is needed and the scores are not perturbed by per-op state resets.
 *
 * Run with {@code ./gradlew jmh}, or directly, e.g.
 * {@code java -cp build/libs/java-low-latency-0.0.1-SNAPSHOT-jmh.jar:<jmh deps> org.openjdk.jmh.Main OrderEventBenchmark -prof gc}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class OrderEventBenchmark {

    private static final long PRICE_TICKS = OrderBook.ticks(200.02);
    private static final long ORDER_QTY = 100L;
    private static final long RESTING_ORDER_ID = 777L;
    private static final long RESTING_CLIENT_ID = 42L;
    private static final int SIDE_BUY = 0;
    /** Mirrors OrderEvent's private MAX_RESULT_COUNT. */
    private static final int MAX_RESULT_COUNT = 16;
    /** First slot the matcher fills; the slot the loggers read in the common case. */
    private static final int HOT_SLOT = 0;

    private static void commitExecutionResult(OrderEvent event) {
        event.setExecutionResult(PRICE_TICKS, ORDER_QTY, RESTING_ORDER_ID, RESTING_CLIENT_ID);
        event.incResultCount();
    }

    /** Event with all 16 result slots committed, used by the readers. */
    @State(Scope.Thread)
    public static class CommittedEvent {
        final OrderEvent event = new OrderEvent();

        @Setup(Level.Iteration)
        public void setUp() {
            event.reset();
            event.quantity = ORDER_QTY;
            event.side = SIDE_BUY;
            for (int i = 0; i < MAX_RESULT_COUNT; i++) {
                commitExecutionResult(event);
            }
        }
    }

    /** Event whose writers keep overwriting slot 0 (resultCount stays 0). */
    @State(Scope.Thread)
    public static class WritableEvent {
        final OrderEvent event = new OrderEvent();

        @Setup(Level.Iteration)
        public void setUp() {
            event.reset();
            event.quantity = ORDER_QTY;
            event.side = SIDE_BUY;
        }
    }

    /** Event whose last committed result is a cancellation, for {@code isCancelled()}. */
    @State(Scope.Thread)
    public static class CancelledEvent {
        final OrderEvent event = new OrderEvent();

        @Setup(Level.Iteration)
        public void setUp() {
            event.reset();
            event.setCancelled();
            event.incResultCount();
        }
    }

    // ─── MemorySegment reads ──────────────────────────────────────────────

    @Benchmark
    public int resultType(CommittedEvent s) {
        return s.event.resultType(HOT_SLOT);
    }

    @Benchmark
    public byte failureReason(CommittedEvent s) {
        return s.event.failureReason(HOT_SLOT);
    }

    @Benchmark
    public long executedPriceTicks(CommittedEvent s) {
        return s.event.executedPriceTicks(HOT_SLOT);
    }

    @Benchmark
    public long filledQty(CommittedEvent s) {
        return s.event.filledQty(HOT_SLOT);
    }

    @Benchmark
    public long restingOrderId(CommittedEvent s) {
        return s.event.restingOrderId(HOT_SLOT);
    }

    @Benchmark
    public long restingOrderClientId(CommittedEvent s) {
        return s.event.restingOrderClientId(HOT_SLOT);
    }

    /** Branches on {@code side} and then reads the resting order id. */
    @Benchmark
    public long sellOrderId(CommittedEvent s) {
        return s.event.sellOrderId(HOT_SLOT);
    }

    /** Branches on {@code side} and then reads the resting order id. */
    @Benchmark
    public long buyOrderId(CommittedEvent s) {
        return s.event.buyOrderId(HOT_SLOT);
    }

    /** Everything TradeLoggingHandler pulls from one execution result. */
    @Benchmark
    public void executionResultSnapshot(CommittedEvent s, Blackhole bh) {
        var event = s.event;
        bh.consume(event.resultType(HOT_SLOT));
        bh.consume(event.sellOrderId(HOT_SLOT));
        bh.consume(event.buyOrderId(HOT_SLOT));
        bh.consume(event.executedPriceTicks(HOT_SLOT));
        bh.consume(event.filledQty(HOT_SLOT));
        bh.consume(event.restingOrderId(HOT_SLOT));
        bh.consume(event.restingOrderClientId(HOT_SLOT));
    }

    // ─── MemorySegment writes ─────────────────────────────────────────────

    /** Full fill: writes six fields (type/ids/qty/price) plus the remainingQty field. */
    @Benchmark
    public void setExecutionResultFullFill(WritableEvent s) {
        s.event.setExecutionResult(PRICE_TICKS, ORDER_QTY, RESTING_ORDER_ID, RESTING_CLIENT_ID);
    }

    /** Partial fill: same writes, chooses RESULT_PARTIAL_EXECUTED. */
    @Benchmark
    public void setExecutionResultPartialFill(WritableEvent s) {
        s.event.setExecutionResult(PRICE_TICKS, ORDER_QTY / 2, RESTING_ORDER_ID, RESTING_CLIENT_ID);
    }

    @Benchmark
    public void setNewOrderResult(WritableEvent s) {
        s.event.setNewOrderResult();
    }

    @Benchmark
    public void setCancelledResult(WritableEvent s) {
        s.event.setCancelled();
    }

    @Benchmark
    public void setPriceRejectedResult(WritableEvent s) {
        s.event.setPriceRejectedResult();
    }

    @Benchmark
    public void setSelfTradeRejectedResult(WritableEvent s) {
        s.event.setSelfTradeRejectedResult();
    }

    // ─── Lifecycle ────────────────────────────────────────────────────────

    /** Reads the last committed slot's result type from the segment. */
    @Benchmark
    public boolean isCancelled(CancelledEvent s) {
        return s.event.isCancelled();
    }

    /** Clears the plain fields and the result counter between ring-buffer cycles. */
    @Benchmark
    public void reset(CommittedEvent s) {
        s.event.reset();
    }

    /**
     * One fill from the matcher's point of view: reset the event, write the execution result,
     * then read back the type/price/qty the downstream logger consumes.
     */
    @Benchmark
    public void fillThenReadBack(CommittedEvent s, Blackhole bh) {
        var event = s.event;
        event.reset();
        event.setExecutionResult(PRICE_TICKS, ORDER_QTY, RESTING_ORDER_ID, RESTING_CLIENT_ID);
        event.incResultCount();
        bh.consume(event.resultType(HOT_SLOT));
        bh.consume(event.executedPriceTicks(HOT_SLOT));
        bh.consume(event.filledQty(HOT_SLOT));
    }
}
