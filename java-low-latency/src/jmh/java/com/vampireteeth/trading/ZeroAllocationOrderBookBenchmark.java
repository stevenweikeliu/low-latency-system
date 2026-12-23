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
 * JMH microbenchmarks for {@link ZeroAllocationOrderBook}.
 *
 * <p>Covers both the existing matching hot path and the indexed cancel/modify additions:
 * {@code insertNewOrder} with index maintenance, {@code updateBestAsk} partial/full fills
 * with index cleanup, {@code findOrder} (present and missing), the location accessors
 * {@code orderPrice}/{@code orderSide}/{@code orderQuantity}, in-place
 * {@code updateOrderQuantity}, {@code moveOrderToTail}, {@code cancelOrder}, a
 * cancel-then-reinsert churn composite, and the matching loop's fill-head/rest-residual
 * composite.
 *
 * <p>Unlike {@link PriceLevelBenchmark} and {@link PriceLevelStorageBenchmark}, a book cannot be
 * reconstructed per invocation: each book preallocates the full pooled level set. Mutating
 * states therefore construct one pre-filled book per trial and restore only the one or two
 * orders the measured call consumes in {@code Level.Invocation} setup. Isolated mutator
 * scores include the same cache/branch perturbation caveat as the other microbenchmarks;
 * {@link #fillHeadThenRestResidual(SteadyStateBook)} and
 * {@link #cancelOrderThenInsert(SteadyStateBook)} run against iteration/trial-level state
 * and are the steady-state figures to quote for sustained churn.
 *
 * <p>Run with {@code ./gradlew jmh -PjmhInclude=ZeroAllocationOrderBookBenchmark} or directly,
 * e.g.
 * {@code java -cp build/libs/java-low-latency-0.0.1-SNAPSHOT-jmh.jar:<jmh deps>
 * org.openjdk.jmh.Main ZeroAllocationOrderBookBenchmark -wi 2 -i 3 -f 1}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class ZeroAllocationOrderBookBenchmark {

    private static final long MIN_PRICE_TICK = OrderBook.ticks(195.00);
    private static final long PRICE_TICKS = OrderBook.ticks(200.00);
    private static final long CLIENT_ID = 42L;
    private static final long ORDER_QTY = 100L;

    /**
     * Orders pre-loaded before a measured call. Must stay well below {@link PriceLevel}'s
     * 512-slot capacity; state setup fails loudly if an insertion is rejected.
     */
    private static final int PRE_FILL = 128;

    private static final long MIDDLE_ORDER_ID = PRE_FILL / 2 + 1L;
    private static final long MISSING_ORDER_ID = Long.MAX_VALUE;
    private static final long NEXT_ORDER_ID = PRE_FILL + 1L;

    /** Anchors plus target plus sentinel make the restored level full at PRE_FILL orders. */
    private static final int ANCHOR_COUNT = PRE_FILL - 2;
    private static final long TARGET_ORDER_ID = 10_000L;
    private static final long SENTINEL_ORDER_ID = 10_001L;

    private static void insert(ZeroAllocationOrderBook book, long orderId) {
        book.insertNewOrder(orderId, CLIENT_ID, PRICE_TICKS, ORDER_QTY, orderId, Side.SELL);
        if (book.findOrder(orderId) < 0) {
            throw new IllegalStateException(
                    "OrderBook did not index order " + orderId + "; PRE_FILL=" + PRE_FILL
                            + " may exceed the level capacity");
        }
    }

    /** Pre-filled book used by read-only and in-place-update benchmarks. */
    @State(Scope.Thread)
    public static class PrefilledBook {
        final ZeroAllocationOrderBook book = new ZeroAllocationOrderBook(MIN_PRICE_TICK);
        long middleLocation;

        @Setup(Level.Trial)
        public void setUp() {
            for (long orderId = 1L; orderId <= PRE_FILL; orderId++) {
                insert(book, orderId);
            }
            middleLocation = book.findOrder(MIDDLE_ORDER_ID);
        }
    }

    /** Book with one next order to insert; the previous inserted order is cancelled per call. */
    @State(Scope.Thread)
    public static class InsertingBook {
        final ZeroAllocationOrderBook book = new ZeroAllocationOrderBook(MIN_PRICE_TICK);

        @Setup(Level.Trial)
        public void setUp() {
            for (long orderId = 1L; orderId <= PRE_FILL; orderId++) {
                insert(book, orderId);
            }
        }

        @Setup(Level.Invocation)
        public void removePreviousInsert() {
            // No-op on the first invocation; afterwards frees a tail slot for reuse.
            book.cancelOrder(NEXT_ORDER_ID);
        }
    }

    /**
     * Book restored before each measured call to anchors + target + sentinel, with the target
     * second-to-last so {@code cancelOrder} unlinks an interior slot rather than the tail.
     */
    @State(Scope.Thread)
    public static class CancellingBook {
        final ZeroAllocationOrderBook book = new ZeroAllocationOrderBook(MIN_PRICE_TICK);

        @Setup(Level.Trial)
        public void populateAnchors() {
            for (long orderId = 1L; orderId <= ANCHOR_COUNT; orderId++) {
                insert(book, orderId);
            }
        }

        @Setup(Level.Invocation)
        public void restoreInteriorTarget() {
            // Removes the previous sentinel (no-op on the first call), then re-appends target
            // followed by the sentinel so the target is always an interior, non-tail order.
            book.cancelOrder(SENTINEL_ORDER_ID);
            insert(book, TARGET_ORDER_ID);
            insert(book, SENTINEL_ORDER_ID);
        }
    }

    /**
     * Pre-filled book for steady-state churn composites. Each benchmark using this state
     * mutates different fields, and JMH creates a fresh state instance per benchmark trial.
     */
    @State(Scope.Thread)
    public static class SteadyStateBook {
        final ZeroAllocationOrderBook book = new ZeroAllocationOrderBook(MIN_PRICE_TICK);
        final long[] orderIds = new long[PRE_FILL];
        final long[] locations = new long[PRE_FILL];
        int cursor;
        long nextOrderId = NEXT_ORDER_ID;

        @Setup(Level.Trial)
        public void populate() {
            for (int i = 0; i < PRE_FILL; i++) {
                long orderId = i + 1L;
                insert(book, orderId);
                orderIds[i] = orderId;
                locations[i] = book.findOrder(orderId);
            }
        }
    }

    /** Book with a single head order restored before each measure fill. */
    @State(Scope.Thread)
    public static class FillingBook {
        final ZeroAllocationOrderBook book = new ZeroAllocationOrderBook(MIN_PRICE_TICK);
        long nextOrderId = 1L;

        @Setup(Level.Invocation)
        public void ensureHeadOrder() {
            if (book.bestAskLevel() == null) {
                long orderId = nextOrderId++;
                book.insertNewOrder(orderId, CLIENT_ID, PRICE_TICKS, ORDER_QTY, orderId,
                        Side.SELL);
            }
        }
    }

    // ─── Indexed lookups and resting-order reads ──────────────────────────

    @Benchmark
    public long findOrderPresent(PrefilledBook s) {
        return s.book.findOrder(MIDDLE_ORDER_ID);
    }

    @Benchmark
    public long findOrderMissing(PrefilledBook s) {
        return s.book.findOrder(MISSING_ORDER_ID);
    }

    @Benchmark
    public long orderPrice(PrefilledBook s) {
        return s.book.orderPrice(s.middleLocation);
    }

    @Benchmark
    public int orderSide(PrefilledBook s) {
        return s.book.orderSide(s.middleLocation);
    }

    @Benchmark
    public long orderQuantity(PrefilledBook s) {
        return s.book.orderQuantity(s.middleLocation);
    }

    // ─── Indexed mutations / cancel & modify path ─────────────────────────

    /** Insert a residual order into an existing level, reusing a freed slot and indexing it. */
    @Benchmark
    public void insertNewOrder(InsertingBook s) {
        s.book.insertNewOrder(NEXT_ORDER_ID, CLIENT_ID, PRICE_TICKS, ORDER_QTY,
                NEXT_ORDER_ID, Side.SELL);
    }

    /** Reduce a middle order's quantity in place; location and index entry stay unchanged. */
    @Benchmark
    public void updateOrderQuantity(PrefilledBook s) {
        s.book.updateOrderQuantity(s.middleLocation, ORDER_QTY / 2);
    }

    /** Move the current head to the tail, cycling all pre-filled locations (always a relink). */
    @Benchmark
    public void moveOrderToTail(SteadyStateBook s) {
        long location = s.locations[s.cursor];
        s.cursor = s.cursor + 1 == PRE_FILL ? 0 : s.cursor + 1;
        s.book.moveOrderToTail(location);
    }

    /** Cancel an interior order: unlink slot, remove index entry, keep non-empty level. */
    @Benchmark
    public boolean cancelOrder(CancellingBook s) {
        return s.book.cancelOrder(TARGET_ORDER_ID);
    }

    // ─── Steady state ─────────────────────────────────────────────────────

    /** Arbitrary cancel + reinsert at constant capacity, including index remove/insert. */
    @Benchmark
    public boolean cancelOrderThenInsert(SteadyStateBook s) {
        long orderId = s.orderIds[s.cursor];
        s.cursor = s.cursor + 1 == PRE_FILL ? 0 : s.cursor + 1;
        boolean cancelled = s.book.cancelOrder(orderId);
        s.book.insertNewOrder(orderId, CLIENT_ID, PRICE_TICKS, ORDER_QTY, orderId, Side.SELL);
        return cancelled;
    }

    /**
     * Matching loop steady state at book level: fill the best ask head, remove it from the
     * index, and rest the residual at the tail with a fresh index entry.
     */
    @Benchmark
    public long fillHeadThenRestResidual(SteadyStateBook s) {
        var book = s.book;
        long filledOrderId = book.bestAskOrderId();
        book.updateBestAsk(0L);
        long orderId = s.nextOrderId++;
        book.insertNewOrder(orderId, CLIENT_ID, PRICE_TICKS, ORDER_QTY, orderId, Side.SELL);
        return filledOrderId;
    }

    /** Reduce the best ask head quantity in place (partial fill path). */
    @Benchmark
    public void updateBestAskPartialFill(FillingBook s) {
        s.book.updateBestAsk(ORDER_QTY / 2);
    }

    /** Fill and remove the best ask head; state setup restores one order per invocation. */
    @Benchmark
    public void updateBestAskFullFill(FillingBook s) {
        s.book.updateBestAsk(0L);
    }
}
