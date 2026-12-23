package com.vampireteeth.trading;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

import java.util.concurrent.TimeUnit;

/**
 * JMH microbenchmarks for {@link PriceLevel}'s fixed-capacity intrusive doubly linked storage.
 *
 * <p>Covers the operations the cancel/modify path adds on top of the matching loop:
 * append at tail (fresh and reusing a freed slot), remove head/middle/tail, move-to-tail
 * (head and middle), in-place quantity update, O(1) reset, and two steady-state churn
 * composites that remove and re-append orders at constant capacity.
 *
 * <p>Mutating benchmarks run against {@link DrainingList}, whose {@code Level.Invocation}
 * setup rebuilds an identical list before every measured call. As in
 * {@link PriceLevelBenchmark}, invocation-level setup perturbs caches and branch predictors
 * for sub-10 ns operations, so the isolated mutator scores are best compared against each
 * other; the steady-state composites use iteration-level setup and are the figures to quote
 * for sustained remove+append churn.
 *
 * <p>Run with {@code ./gradlew jmh -PjmhInclude=PriceLevelStorageBenchmark} or directly, e.g.
 * {@code java -cp build/libs/java-low-latency-0.0.1-SNAPSHOT-jmh.jar:<jmh deps> org.openjdk.jmh.Main PriceLevelStorageBenchmark -prof gc}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class PriceLevelStorageBenchmark {

    private static final long PRICE_TICKS = OrderBook.ticks(200.00);
    private static final long ORDER_QTY = 100L;
    private static final long CLIENT_ID = 42L;

    /**
     * Orders pre-loaded before a measured call. Must stay well below {@link PriceLevel}'s
     * 512-slot capacity; {@link #fill(PriceLevel)} fails loudly if an append is rejected.
     */
    private static final int PRE_FILL = 128;

    /** Slot of the middle pre-filled order when the list is filled sequentially from empty. */
    private static final int MIDDLE_SLOT = PRE_FILL / 2;

    /** Coprime stride so the arbitrary-churn composite sweeps head, middle and tail slots. */
    private static final int ARBITRARY_CHURN_STRIDE = 47;

    /** Id used by measured appends; never collides with the 1..PRE_FILL pre-filled range. */
    private static final long NEXT_ORDER_ID = PRE_FILL + 1L;

    private static void fill(PriceLevel level) {
        level.reset(PRICE_TICKS);
        for (long orderId = 1L; orderId <= PRE_FILL; orderId++) {
            if (level.addOrderSlot(orderId, ORDER_QTY, CLIENT_ID) < 0) {
                throw new IllegalStateException(
                        "PriceLevel rejected order " + orderId + "; PRE_FILL=" + PRE_FILL
                                + " exceeds the list capacity");
            }
        }
    }

    /** List rebuilt before every invocation for benchmarks that mutate it. */
    @State(Scope.Thread)
    public static class DrainingList {
        final PriceLevel list = new PriceLevel();

        @Setup(Level.Invocation)
        public void setUp() {
            fill(list);
        }
    }

    /** Pre-filled list with one removed slot, so the measured add pops the free list. */
    @State(Scope.Thread)
    public static class ListWithFreedSlot {
        final PriceLevel list = new PriceLevel();

        @Setup(Level.Invocation)
        public void setUp() {
            fill(list);
            list.removeSlot(list.head());
        }
    }

    /** List kept near capacity across iterations for steady-state churn benchmarks. */
    @State(Scope.Thread)
    public static class ChurningList {
        final PriceLevel list = new PriceLevel();
        final int[] slots = new int[PRE_FILL];
        int cursor;
        long nextOrderId;

        @Setup(Level.Iteration)
        public void setUp() {
            list.reset(PRICE_TICKS);
            for (int i = 0; i < PRE_FILL; i++) {
                int slot = list.addOrderSlot(i + 1L, ORDER_QTY, CLIENT_ID);
                if (slot < 0) {
                    throw new IllegalStateException(
                            "PriceLevel rejected order " + (i + 1L) + "; PRE_FILL=" + PRE_FILL
                                    + " exceeds the list capacity");
                }
                slots[i] = slot;
            }
            cursor = 0;
            nextOrderId = NEXT_ORDER_ID;
        }

        int nextSlotForArbitraryChurn() {
            int slot = slots[cursor];
            cursor += ARBITRARY_CHURN_STRIDE;
            while (cursor >= PRE_FILL) {
                cursor -= PRE_FILL;
            }
            return slot;
        }
    }

    // ─── Add / free-list reuse ────────────────────────────────────────────

    /** Append a new order to the tail using the next never-used slot. */
    @Benchmark
    public int appendTail(DrainingList s) {
        return s.list.addOrderSlot(NEXT_ORDER_ID, ORDER_QTY, CLIENT_ID);
    }

    /** Append a new order to the tail by popping a previously removed slot from the free list. */
    @Benchmark
    public int appendReusingFreedSlot(ListWithFreedSlot s) {
        return s.list.addOrderSlot(NEXT_ORDER_ID, ORDER_QTY, CLIENT_ID);
    }

    // ─── Removal ──────────────────────────────────────────────────────────

    /** Unlink and free the head order. */
    @Benchmark
    public long removeHead(DrainingList s) {
        return s.list.removeSlot(s.list.head());
    }

    /** Unlink and free a middle order, relinking its neighbours. */
    @Benchmark
    public long removeMiddle(DrainingList s) {
        return s.list.removeSlot(MIDDLE_SLOT);
    }

    /** Unlink and free the tail order, updating the tail pointer. */
    @Benchmark
    public long removeTail(DrainingList s) {
        return s.list.removeSlot(s.list.tail());
    }

    // ─── Priority changes / quantity updates ──────────────────────────────

    /** Unlink the head and re-append it to the tail without changing volume. */
    @Benchmark
    public void moveHeadToTail(DrainingList s) {
        s.list.moveToTail(s.list.head());
    }

    /** Unlink a middle order and re-append it to the tail without changing volume. */
    @Benchmark
    public void moveMiddleToTail(DrainingList s) {
        s.list.moveToTail(MIDDLE_SLOT);
    }

    /** Reduce a middle order's quantity in place. */
    @Benchmark
    public void updateQuantity(DrainingList s) {
        s.list.updateQuantity(MIDDLE_SLOT, ORDER_QTY / 2);
    }

    /** Recycle the list back into the book's level pool in O(1). */
    @Benchmark
    public void reset(DrainingList s) {
        s.list.reset(PRICE_TICKS);
    }

    // ─── Steady state ─────────────────────────────────────────────────────

    /** FIFO queue churn: remove the head and append a new order at the tail. */
    @Benchmark
    public long removeHeadThenAppend(ChurningList s) {
        var list = s.list;
        long removedOrderId = list.removeSlot(list.head());
        return list.addOrderSlot(s.nextOrderId++, ORDER_QTY, CLIENT_ID) < 0 ? -1L : removedOrderId;
    }

    /**
     * Arbitrary cancel+insert churn at constant capacity: sweep slots across head, middle
     * and tail positions, freeing each slot and immediately reusing it for a new tail order.
     */
    @Benchmark
    public long removeArbitraryThenAppend(ChurningList s) {
        var list = s.list;
        long removedOrderId = list.removeSlot(s.nextSlotForArbitraryChurn());
        return list.addOrderSlot(s.nextOrderId++, ORDER_QTY, CLIENT_ID) < 0 ? -1L : removedOrderId;
    }
}
