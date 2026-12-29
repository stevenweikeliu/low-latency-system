package com.vampireteeth.trading;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Matcher-level benchmark for {@link OrderType#MARKET} orders against a reused
 * {@link ZeroAllocationOrderBook} and {@link OrderEvent}.
 *
 * <p>Each scenario's {@code @State} preloads fresh resting sell liquidity in
 * {@code @Setup(Level.Invocation)} so the measured loop contains only repeated event resets and
 * calls to {@link OrderMatcher#matchNew(OrderBook, OrderEvent)}. Reported time is per incoming
 * market (or baseline crossing limit) order, not per fill.
 */
public class MarketOrderBenchmark {

    static final int BATCH_SIZE = 256;
    static final long MIN_PRICE_TICK = OrderBook.ticks(195.00);
    static final long BASE_PRICE = OrderBook.ticks(200.00);
    static final int RESTING_CLIENT_ID = 100;
    static final int AGGRESSOR_CLIENT_ID = 200;
    static final long AGGRESSOR_ID_BASE = 1_000_000L;

    static final class Harness {
        final ZeroAllocationOrderBook book = new ZeroAllocationOrderBook(MIN_PRICE_TICK);
        final OrderMatcher matcher = new OrderMatcher();
        final OrderEvent event = new OrderEvent();

        void resetMarketEvent(long orderId, long quantity) {
            resetEvent(orderId, 0L, quantity, OrderType.MARKET);
        }

        void resetLimitEvent(long orderId, long priceTicks, long quantity) {
            resetEvent(orderId, priceTicks, quantity, OrderType.LIMIT);
        }

        private void resetEvent(long orderId, long priceTicks, long quantity, int orderType) {
            event.reset();
            event.orderId = orderId;
            event.clientId = AGGRESSOR_CLIENT_ID;
            event.symbolId = 0;
            event.priceTicks = priceTicks;
            event.quantity = quantity;
            event.side = Side.BUY;
            event.action = OrderAction.NEW;
            event.orderType = orderType;
            event.seq = orderId;
        }
    }

    private static void insertResting(ZeroAllocationOrderBook book, long orderId, long price) {
        if (!book.insertNewOrder(orderId, RESTING_CLIENT_ID, price, 1L, orderId, Side.SELL)) {
            throw new IllegalStateException("Failed to preload resting order " + orderId);
        }
    }

    private static void preloadFlat(Harness harness) {
        for (long orderId = 1; orderId <= BATCH_SIZE; orderId++) {
            insertResting(harness.book, orderId, BASE_PRICE);
        }
    }

    private static void runMarket(Harness harness, long quantity, Blackhole bh) {
        for (int i = 0; i < BATCH_SIZE; i++) {
            long orderId = AGGRESSOR_ID_BASE + i;
            harness.resetMarketEvent(orderId, quantity);
            harness.matcher.matchNew(harness.book, harness.event);
            bh.consume(harness.event.resultCount());
        }
    }

    @State(Scope.Thread)
    public static class OneAskState {
        final Harness harness = new Harness();

        @Setup(Level.Invocation)
        public void setUp() {
            preloadFlat(harness);
        }
    }

    @State(Scope.Thread)
    public static class TenLevelsState {
        final Harness harness = new Harness();

        @Setup(Level.Invocation)
        public void setUp() {
            for (int i = 0; i < BATCH_SIZE * 10; i++) {
                insertResting(harness.book, i + 1L, BASE_PRICE + (long) i * 50L);
            }
        }
    }

    @State(Scope.Thread)
    public static class PartialCancelState {
        final Harness harness = new Harness();

        @Setup(Level.Invocation)
        public void setUp() {
            preloadFlat(harness);
        }
    }

    @State(Scope.Thread)
    public static class EmptyBookState {
        final Harness harness = new Harness();

        @Setup(Level.Invocation)
        public void setUp() {
            // No resting liquidity: measures the terminal market-unfilled cancel path.
        }
    }

    @State(Scope.Thread)
    public static class LastSlotCancelState {
        final Harness harness = new Harness();
        boolean preloaded;

        @Setup(Level.Invocation)
        public void setUp() {
            if (preloaded) {
                long maxOrderId = (long) BATCH_SIZE * 17L;
                for (long orderId = 1; orderId <= maxOrderId; orderId++) {
                    harness.book.cancelOrder(orderId);
                }
            }
            for (int i = 0; i < BATCH_SIZE * 17; i++) {
                insertResting(harness.book, i + 1L, BASE_PRICE + (long) (i >>> 9));
            }
            preloaded = true;
        }
    }

    @State(Scope.Thread)
    public static class LimitCrossState {
        final Harness harness = new Harness();

        @Setup(Level.Invocation)
        public void setUp() {
            preloadFlat(harness);
        }
    }

    @Benchmark
    @OperationsPerInvocation(BATCH_SIZE)
    public void marketOrderSweepsOneAsk(OneAskState state, Blackhole bh) {
        runMarket(state.harness, 1L, bh);
    }

    @Benchmark
    @OperationsPerInvocation(BATCH_SIZE)
    public void marketOrderSweepsTenLevels(TenLevelsState state, Blackhole bh) {
        runMarket(state.harness, 10L, bh);
    }

    @Benchmark
    @OperationsPerInvocation(BATCH_SIZE)
    public void marketOrderPartialFillThenTerminalCancel(PartialCancelState state, Blackhole bh) {
        runMarket(state.harness, 2L, bh);
    }

    @Benchmark
    @OperationsPerInvocation(BATCH_SIZE)
    public void marketOrderEmptyBookTerminalCancel(EmptyBookState state, Blackhole bh) {
        runMarket(state.harness, 1L, bh);
    }

    @Benchmark
    @OperationsPerInvocation(BATCH_SIZE)
    public void marketOrderLastSlotTerminalCancel(LastSlotCancelState state, Blackhole bh) {
        runMarket(state.harness, 17L, bh);
    }

    @Benchmark
    @OperationsPerInvocation(BATCH_SIZE)
    public void limitOrderCrossesOneAsk(LimitCrossState state, Blackhole bh) {
        for (int i = 0; i < BATCH_SIZE; i++) {
            long orderId = AGGRESSOR_ID_BASE + i;
            state.harness.resetLimitEvent(orderId, BASE_PRICE, 1L);
            state.harness.matcher.matchNew(state.harness.book, state.harness.event);
            bh.consume(state.harness.event.resultCount());
        }
    }
}
