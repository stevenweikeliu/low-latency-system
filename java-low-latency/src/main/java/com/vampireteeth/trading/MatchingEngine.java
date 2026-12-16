package com.vampireteeth.trading;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;
import net.openhft.affinity.AffinityStrategies;
import net.openhft.affinity.AffinityThreadFactory;
import org.agrona.collections.Int2ObjectHashMap;

public class MatchingEngine {

    public static final IllegalStateException CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING = new IllegalStateException("Cannot set up order book when running");
    public static final IllegalStateException ORDER_BOOK_NOT_FOUND = new IllegalStateException("Order book not found");
    private static final EventHandler<OrderEvent> NOOP_HANDLER = (event, sequence, endOfBatch) -> { /* no-op */};

    private final Int2ObjectHashMap<OrderBook> books = new Int2ObjectHashMap<>();
    private final Disruptor<OrderEvent> orderDisruptor;
    private final RingBuffer<OrderEvent> orderRing;
    private final RunningTracker running;
    private final TradeLogger logger;

    private class OrderMatchingHandler implements EventHandler<OrderEvent> {

        @Override
        public void onEvent(OrderEvent event, long sequence, boolean endOfBatch) throws Exception {
            onOrderEvent(event);
        }
    }

    private static class TradeLoggingHandler implements EventHandler<OrderEvent> {

        private final TradeLogger logger;

        private TradeLoggingHandler(TradeLogger logger) {
            this.logger = logger;
        }

        @Override
        public void onEvent(OrderEvent event, long sequence, boolean endOfBatch) throws Exception {
            for (int i = 0; i < event.resultCount(); i++) {
                switch (event.resultType(i)) {
                    case OrderEvent.ResultType.RESULT_FULLY_EXECUTED -> {
                        logger.logExecution(sequence, event.restingOrderId(i), event.executedPriceTicks(i), event.filledQty(i));
                    }
                    case OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED -> {
                        logger.logExecution(sequence, event.restingOrderId(i), event.executedPriceTicks(i), event.filledQty(i));
                        logger.logOrderNew(sequence, event.orderId(), event.priceTicks(), event.remainingQty());
                    }
                    case OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED ->
                            logger.logSelfTradeRejected(sequence, event.orderId(), event.restingOrderId(i), event.restingOrderClientId(i));
                    case OrderEvent.ResultType.RESULT_PRICE_REJECTED, OrderEvent.ResultType.RESULT_CANCELLED -> {
                        logger.logOrderCancelled(sequence, event.orderId(), event.failureReason(i));
                    }
                    case OrderEvent.ResultType.RESULT_NEW_ORDER -> {
                        logger.logOrderNew(sequence, event.orderId(), event.priceTicks(), event.remainingQty());
                    }
                }
            }
        }
    }

    public MatchingEngine(int orderBufferSize) throws Exception {
        this(orderBufferSize, NOOP_HANDLER);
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
        // Order ring (ingress)
        Disruptor<OrderEvent> orderDisruptor = new Disruptor<>(
                OrderEvent::new,
                orderBufferSize,
                multiCoreThreadFactory,
                ProducerType.SINGLE,
                new BusySpinWaitStrategy()
        );
        this.orderDisruptor = orderDisruptor;
        this.logger = logger != null ? logger : new ZeroAllocationTradeLogger(multiCoreThreadFactory);
        orderDisruptor
                .handleEventsWith(new OrderMatchingHandler())
                .then(new TradeLoggingHandler(this.logger), orderEventHandler);

        this.orderRing = orderDisruptor.getRingBuffer();
        this.running = new RunningTrackerWithVarHandle();
    }

    public MatchingEngine setUpOrderBook(int symbolId, long minPriceTick) {
        if (running.isRunning()) {
            throw CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING;
        }
        if (books.containsKey(symbolId)) {
            return this;
        }
        books.put(symbolId, new ZeroAllocationOrderBook(minPriceTick));
        return this;
    }

    public void start() {
        this.logger.start();
        this.orderDisruptor.start();
    }

    public void shutDown() {
        this.orderDisruptor.shutdown();
        this.logger.shutDown();
    }

    // ─── Called by the matching thread ONLY ───────────────────────────

    private void onOrderEvent(OrderEvent event) {
        int symbolId = event.symbolId();
        OrderBook book = books.get(symbolId);
        if (book == null) {
            throw ORDER_BOOK_NOT_FOUND;
        }

        switch (event.action()) {
            case 0: // NEW
                handleNew(book, event);
                break;
            case 1: // CANCEL
                // TODO: remove from book by orderId
                event.setCancelled();
                event.incResultCount();
                // logger.logOrderCancelled(System.nanoTime(), event.orderId, 0);
                break;
            case 2: // REPLACE
                // TODO: cancel + re-insert
                break;
        }
    }

    private void handleNew(OrderBook book, OrderEvent event) {
        long price = event.priceTicks();
        long remaining = event.quantity();
        long orderId = event.orderId();
        long clientId = event.clientId();
        int side = event.side();
        int symbolId = event.symbolId();

        if (!book.priceRangeCheck(event.priceTicks(), event.side())) {
            event.setPriceRejectedResult();
            event.incResultCount();
            return;
        }
        if (side == 0) {
            // BUY: walk the ASK side
            handleBuy(book, remaining, price, clientId, orderId, symbolId, event);
        } else {
            // SELL: walk the BID side
            handleSell(book, remaining, price, clientId, orderId, symbolId, event);
        }
    }

    private void handleBuy(OrderBook book, long remaining, long price, long clientId, long orderId, int symbolId, OrderEvent event) {
        var bestAsk = book.bestAsk();
        var bestAskClientId = book.bestAskClientId();
        var bestAskOrderId = book.bestAskOrderId();
        var bestAskQuantity = book.bestAskOrderQuantity();
        var bestAskPriceTicks = book.bestAskPriceTicks();

        while (remaining > 0 && bestAsk <= price) {
            if (bestAskClientId < 0) break;

            // Self-trade check
            if (bestAskClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
                // logger.logSelfTradeRejected(System.nanoTime(), orderId, bestAskOrderId, clientId);
                break;
            }

            long fillQty = Math.min(remaining, bestAskQuantity);
            remaining -= fillQty;
            var balanceQty = bestAskQuantity - fillQty;
            book.updateBestAsk(balanceQty);
            event.setExecutionResult(bestAskPriceTicks, fillQty, bestAskOrderId, bestAskClientId);
            event.incResultCount();
            // logger.logExecution(System.nanoTime(), bestAskOrderId, bestAskPriceTicks, fillQty);
            if (balanceQty == 0) {
                bestAsk = book.bestAsk();
                bestAskClientId = book.bestAskClientId();
                bestAskOrderId = book.bestAskOrderId();
                bestAskQuantity = book.bestAskOrderQuantity();
                bestAskPriceTicks = book.bestAskPriceTicks();
            }
        }
        // Residual rests on the bid side
        if (remaining > 0 && !event.isCancelled()) {
            try {
                book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), 0);
                event.setNewOrderResult();
                event.incResultCount();
                // logger.logOrderNew(System.nanoTime(), orderId, price, remaining);
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
                // logger.logOrderCancelled(System.nanoTime(), orderId, 0xFFFF);
            }
        }
    }

    private void handleSell(OrderBook book, long remaining, long price, long clientId, long orderId, int symbolId, OrderEvent event) {
        var bestBid = book.bestBid();
        var bestBidClientId = book.bestBidClientId();
        var bestBidOrderId = book.bestBidOrderId();
        var bestBidQuantity = book.bestBidOrderQuantity();
        var bestBidPriceTicks = book.bestBidPriceTicks();

        while (remaining > 0 && bestBid >= price) {
            if (bestBidClientId < 0) break;

            if (bestBidClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
                // logger.logSelfTradeRejected(System.currentTimeMillis(), orderId, bestBidClientId, clientId);
                break;
            }

            long fillQty = Math.min(remaining, bestBidQuantity);
            remaining -= fillQty;
            var balanceQty = bestBidQuantity - fillQty;
            book.updateBestBid(bestBidQuantity - fillQty);
            event.setExecutionResult(bestBidPriceTicks, fillQty, bestBidOrderId, bestBidClientId);
            event.incResultCount();
            // logger.logExecution(System.nanoTime(), bestBidOrderId, bestBidPriceTicks, fillQty);
            if (balanceQty == 0) {
                bestBid = book.bestBid();
                bestBidClientId = book.bestBidClientId();
                bestBidOrderId = book.bestBidOrderId();
                bestBidQuantity = book.bestBidOrderQuantity();
                bestBidPriceTicks = book.bestBidPriceTicks();
            }
        }
        if (remaining > 0 && !event.isCancelled()) {

            try {
                book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), 1);
                event.setNewOrderResult();
                event.incResultCount();
                // logger.logOrderNew(System.nanoTime(), orderId, price, remaining);
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
                // logger.logOrderCancelled(System.nanoTime(), orderId, 0xFFFF);
            }
        }
    }

    // ─── Public API ───────────────────────────────────────────────────

    public long publishOrder(long orderId, long clientId, int symbolId,
                            long priceTicks, long quantity, int side, int action) {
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
            event.seq = seq;
        } finally {
            orderRing.publish(seq);
        }
        return seq;
    }

    public OrderBook getBook(int symbolId) {
        return books.get(symbolId);
    }
}