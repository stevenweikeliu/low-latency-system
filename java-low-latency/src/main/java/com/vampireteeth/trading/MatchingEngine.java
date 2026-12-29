package com.vampireteeth.trading;

import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import net.openhft.affinity.AffinityStrategies;
import net.openhft.affinity.AffinityThreadFactory;

import java.nio.file.Files;
import java.nio.file.Path;

public class MatchingEngine {

    private static final Path DEFAULT_JOURNAL_DIRECTORY = Path.of("logs");
    private static final String DEFAULT_JOURNAL_FILE_PREFIX = "trading-journal.bin";
    private static final long DEFAULT_JOURNAL_MAX_FILE_SIZE_BYTES = 1L << 27; // 128 MB

    public static final IllegalStateException CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING =
            StacklessExceptions.illegalState("Cannot set up order book when running");
    public static final IllegalStateException ORDER_BOOK_NOT_FOUND =
            StacklessExceptions.illegalState("Order book not found");

    private final OrderBooks books;
    private final RingBuffer<OrderEvent> orderRing;
    private final RunningTracker running;
    private final MatchingPipeline pipeline;

    private static final class OrderMatchingHandler implements EventHandler<OrderEvent> {

        private final OrderBooks books;
        private final OrderEventProcessor processor = new OrderEventProcessor();

        private OrderMatchingHandler(OrderBooks books) {
            this.books = books;
        }

        @Override
        public void onEvent(OrderEvent event, long sequence, boolean endOfBatch) {
            OrderBook book = books.get(event.symbolId());
            if (book == null) {
                throw ORDER_BOOK_NOT_FOUND;
            }
            processor.process(book, event);
        }
    }

    public MatchingEngine(int orderBufferSize) throws Exception {
        this(orderBufferSize, (EventHandler<OrderEvent>) null);
    }

    public MatchingEngine(int orderBufferSize, EventHandler<OrderEvent> orderEventHandler) throws Exception {
        this(orderBufferSize, orderEventHandler, null);
    }

    /**
     * @param logger trade logger to use, or {@code null} to create the default 128 MB journal logger
     *               on the same affinity thread factory as the pipeline threads. The engine takes
     *               ownership of a non-null logger and calls its {@code shutDown()} in
     *               {@link #shutDown()}; do not pass a logger shared with another engine.
     */
    public MatchingEngine(int orderBufferSize, EventHandler<OrderEvent> orderEventHandler, TradeLogger logger) throws Exception {
        // Automatically assigns each new Disruptor handler thread to a distinct physical core on the same CPU socket
        var multiCoreThreadFactory = new AffinityThreadFactory(
                "disruptor-pipeline",
                true, // Daemon
                AffinityStrategies.SAME_SOCKET,     // Keep threads on the same NUMA socket
                AffinityStrategies.DIFFERENT_CORE   // Ensure each handler gets its own physical core
        );
        this.books = new OrderBooks(ZeroAllocationOrderBook::new);
        this.running = new RunningTrackerWithVarHandle();
        TradeLogger tradeLogger = logger;
        if (tradeLogger == null) {
            Files.createDirectories(DEFAULT_JOURNAL_DIRECTORY);
            tradeLogger = new ZeroAllocationTradeLogger(
                    multiCoreThreadFactory,
                    new MemoryMappedFileJournaler(
                            DEFAULT_JOURNAL_DIRECTORY,
                            DEFAULT_JOURNAL_FILE_PREFIX,
                            DEFAULT_JOURNAL_MAX_FILE_SIZE_BYTES,
                            multiCoreThreadFactory));
        }
        this.pipeline = new MatchingPipeline(
                orderBufferSize,
                multiCoreThreadFactory,
                new OrderMatchingHandler(books),
                tradeLogger,
                orderEventHandler);
        this.orderRing = pipeline.ringBuffer();
    }

    public MatchingEngine setUpOrderBook(int symbolId, long minPriceTick) {
        if (running.isRunning()) {
            throw CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING;
        }
        books.setUp(symbolId, minPriceTick);
        return this;
    }

    public void start() {
        running.setRunning(true);
        pipeline.start();
    }

    public void shutDown() {
        running.setRunning(false);
        pipeline.shutDown();
    }

    // ─── Public API ───────────────────────────────────────────────────

    public long publishOrder(long orderId, long clientId, int symbolId,
                            long priceTicks, long quantity, int side, int action) {
        return publishOrder(orderId, clientId, symbolId, priceTicks, quantity, side, action,
                OrderType.LIMIT);
    }

    public long publishOrder(long orderId, long clientId, int symbolId,
                            long priceTicks, long quantity, int side, int action, int orderType) {
        long seq = orderRing.next();
        try {
            var event = orderRing.get(seq);
            event.reset();
            event.orderId = orderId;
            event.clientId = clientId;
            event.symbolId = symbolId;
            event.priceTicks = priceTicks;
            event.quantity = quantity;
            event.side = side;
            event.action = action;
            event.orderType = orderType;
            event.seq = seq;
        } finally {
            orderRing.publish(seq);
        }
        return seq;
    }

    public long publishMarketOrder(long orderId, long clientId, int symbolId,
                                   long quantity, int side) {
        return publishOrder(orderId, clientId, symbolId, 0L, quantity, side, OrderAction.NEW,
                OrderType.MARKET);
    }

    public OrderBook getBook(int symbolId) {
        return books.get(symbolId);
    }
}
