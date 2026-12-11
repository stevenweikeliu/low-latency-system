package com.vampireteeth.trading;

import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import net.openhft.affinity.AffinityLock;
import net.openhft.affinity.AffinityStrategies;
import net.openhft.affinity.AffinityThreadFactory;
import org.agrona.collections.Int2ObjectHashMap;

import java.util.concurrent.atomic.AtomicLong;

public class MatchingEngine {

    public static final IllegalStateException CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING = new IllegalStateException("Cannot set up order book when running");
    public static final IllegalStateException ORDER_BOOK_NOT_FOUND = new IllegalStateException("Order book not found");
    private final Int2ObjectHashMap<OrderBook> books = new Int2ObjectHashMap<>();
    private final AtomicLong seqCounter = new AtomicLong(0);
    private final Disruptor<OrderEvent> orderDisruptor;
    private final Disruptor<TradeEvent> tradeDisruptor;
    private final RingBuffer<OrderEvent> orderRing;
    private final RingBuffer<TradeEvent> tradeRing;
    private final TradeLogger logger;
    private final Thread loggingThread;
    private final RunningTracker running;

    public MatchingEngine(int orderBufferSize, int tradeBufferSize) throws Exception {
        EventHandler<TradeEvent> noopHandler = (_e, s, e) -> {};
        this(orderBufferSize, tradeBufferSize, noopHandler);
    }

    public MatchingEngine(int orderBufferSize, int tradeBufferSize, EventHandler<TradeEvent> tradeEventHandler) throws Exception {

        // Automatically assigns each new Disruptor handler thread to a distinct physical core on the same CPU socket
        var multiCoreThreadFactory = new AffinityThreadFactory(
                "disruptor-pipeline",
                true, // Daemon
                AffinityStrategies.SAME_SOCKET,     // Keep threads on the same NUMA socket
                AffinityStrategies.DIFFERENT_CORE   // Ensure each handler gets its own physical core
        );
        // Trade ring (downstream)
        Disruptor<TradeEvent> tradeDisruptor = new Disruptor<>(
                TradeEvent::new,
                tradeBufferSize,
                multiCoreThreadFactory
        );
        tradeDisruptor.handleEventsWith(tradeEventHandler);
        this.tradeDisruptor = tradeDisruptor;
        this.tradeRing = tradeDisruptor.getRingBuffer();

        // Order ring (ingress)
        Disruptor<OrderEvent> orderDisruptor = new Disruptor<>(
                OrderEvent::new,
                orderBufferSize,
                multiCoreThreadFactory
        );
        this.orderDisruptor = orderDisruptor;
        orderDisruptor.handleEventsWith((event, seq, eob) ->
                onOrderEvent(event)
        );
        this.orderRing = orderDisruptor.getRingBuffer();
        // logging thread
        this.logger = new ZeroAllocationTradeLogger();
        this.running = new RunningTrackerWithVarHandle();
        // this.running = new RunningTrackerWithVolatile();
        this.loggingThread = new Thread(() -> {
            try (AffinityLock lock = AffinityLock.acquireLock()) {
                while(running.isRunning()) {
                    var workDone = this.logger.drainLogs();
                    if (workDone == 0) {
                        Thread.onSpinWait();
                    }
                }
            }
        }, "match-engine-logging-consumer-thread");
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
        this.running.setRunning(true);
        this.loggingThread.start();
        this.tradeDisruptor.start();
        this.orderDisruptor.start();
    }

    public void shutDown() {
        this.orderDisruptor.shutdown();
        this.tradeDisruptor.shutdown();
        try {
            this.loggingThread.join(10_000);
        } catch (InterruptedException e) {
            // ignored
        }
        this.running.setRunning(false);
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
                logger.logOrderCancelled(System.nanoTime(), event.orderId, 0);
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

        if (side == 0) {
            // BUY: walk the ASK side
            handleBuy(book, remaining, price, clientId, orderId, symbolId);
        } else {
            // SELL: walk the BID side
            handleSell(book, remaining, price, clientId, orderId, symbolId);
        }
    }

    private void handleBuy(OrderBook book, long remaining, long price, long clientId, long orderId, int symbolId) {
        var bestAsk = book.bestAsk();
        var bestAskClientId = book.bestAskClientId();
        var bestAskOrderId = book.bestAskOrderId();
        var bestAskQuantity = book.bestAskOrderQuantity();
        var bestAskPriceTicks = book.bestAskPriceTicks();

        while (remaining > 0 && bestAsk <= price) {
            if (bestAskClientId < 0) break;

            // Self-trade check
            if (bestAskClientId == clientId) {
                logger.logSelfTradeRejected(System.nanoTime(), orderId, bestAskOrderId, clientId);
                break;
            }

            long fillQty = Math.min(remaining, bestAskQuantity);
            remaining -= fillQty;
            var balanceQty = bestAskQuantity - fillQty;
            book.updateBestAsk(balanceQty);
            emitTrade(book, orderId, bestAskOrderId, bestAskPriceTicks, fillQty, symbolId);
            logger.logExecution(System.nanoTime(), bestAskOrderId, bestAskPriceTicks, fillQty);
            if (balanceQty == 0) {
                bestAsk = book.bestAsk();
                bestAskClientId = book.bestAskClientId();
                bestAskOrderId = book.bestAskOrderId();
                bestAskQuantity = book.bestAskOrderQuantity();
                bestAskPriceTicks = book.bestAskPriceTicks();
            }
        }
        // Residual rests on the bid side
        if (remaining > 0) {
            try {
                book.insertNewOrder(orderId, clientId, price, remaining, seqCounter.incrementAndGet(), 0);
                logger.logOrderNew(System.nanoTime(), orderId, price, remaining);
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
                logger.logOrderCancelled(System.nanoTime(), orderId, 0xFFFF);
            }
        }
    }

    private void handleSell(OrderBook book, long remaining, long price, long clientId, long orderId, int symbolId) {
        var bestBid = book.bestBid();
        var bestBidClientId = book.bestBidClientId();
        var bestBidOrderId = book.bestBidOrderId();
        var bestBidQuantity = book.bestBidOrderQuantity();
        var bestBidPriceTicks = book.bestBidPriceTicks();
        while (remaining > 0 && bestBid >= price) {
            if (bestBidClientId < 0) break;

            if (bestBidClientId == clientId) {
                logger.logSelfTradeRejected(System.currentTimeMillis(), orderId, bestBidClientId, clientId);
                break;
            }

            long fillQty = Math.min(remaining, bestBidQuantity);
            remaining -= fillQty;
            var balanceQty = bestBidQuantity - fillQty;
            book.updateBestBid(bestBidQuantity - fillQty);
            emitTrade(book, bestBidOrderId, orderId, bestBidPriceTicks, fillQty, symbolId);
            logger.logExecution(System.nanoTime(), bestBidOrderId, bestBidPriceTicks, fillQty);
            if (balanceQty == 0) {
                bestBid = book.bestBid();
                bestBidClientId = book.bestBidClientId();
                bestBidOrderId = book.bestBidOrderId();
                bestBidQuantity = book.bestBidOrderQuantity();
                bestBidPriceTicks = book.bestBidPriceTicks();
            }
        }
        if (remaining > 0) {

            try {
                book.insertNewOrder(orderId, clientId, price, remaining, seqCounter.incrementAndGet(), 1);
                logger.logOrderNew(System.nanoTime(), orderId, price, remaining);
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
                logger.logOrderCancelled(System.nanoTime(), orderId, 0xFFFF);
            }
        }
    }

    private void emitTrade(OrderBook book, long buyId, long sellId, long priceTicks, long qty, int symbolId) {
        long seq = tradeRing.next();
        try {
            var event = tradeRing.get(seq);
            event.set(buyId, sellId, priceTicks, qty, symbolId, System.nanoTime());
        } finally {
            tradeRing.publish(seq);
        }
    }

    // ─── Public API ───────────────────────────────────────────────────

    public void publishOrder(long orderId, long clientId, int symbolId,
                             long priceTicks, long quantity, int side, int action) {
        long seq = orderRing.next();
        try {
            var event = orderRing.get(seq);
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
    }

    public OrderBook getBook(int symbolId) {
        return books.get(symbolId);
    }
}