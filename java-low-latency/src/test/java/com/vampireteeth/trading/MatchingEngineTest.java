package com.vampireteeth.trading;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MatchingEngineTest {

    private MatchingEngine engine;
    private Queue<OrderEvent> trades;
    private RecordingLogger logger;

    @BeforeEach
    void setUp() throws Exception {
        trades = new ArrayDeque<>();
        logger = new RecordingLogger();
        engine = new MatchingEngine(1024, this::enqueue, logger);
        engine.setUpOrderBook(0, ticks(195.00))
                .start();
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.shutDown();
        }
    }

    private void enqueue(OrderEvent event, long seq, boolean eob) {
        for (int i = 0; i < event.resultCount(); i++) {
            if (event.filledQty(i) > 0) {
                trades.offer(event);
            }
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            // Do nothing
        }
    }

    @Test
    void shouldNotMatchAndRestingWhenBuyPriceIsSmallerThanBestAsks() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
        engine.publishOrder(2, 200, 0, ticks(199.98), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 199.98
        sleep(50);
        assertThat(trades).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(200.02));
        assertThat(book.bestBid()).isEqualTo(ticks(199.98));
    }

    @Test
    void shouldMatchAndTradeWhenBuyPriceIsGreaterThanOrEqualToBestAsks() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
        engine.publishOrder(2, 200, 0, ticks(201.02), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 201.02
        sleep(50);
        assertThat(trades).isNotEmpty();
        var trade = trades.peek();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks(0)).isEqualTo(ticks(200.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(1);
        assertThat(trade.buyOrderId(0)).isEqualTo(2);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE); // asks is empty
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE); // bids is empty
    }

    @Test
    void shouldTradeAndBuyOrderWhenPatialExecuted() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
        engine.publishOrder(2, 200, 0, ticks(201.02), 200, Side.BUY, OrderAction.NEW);  // BUY 100 @ 201.02
        sleep(50);
        assertThat(trades).isNotEmpty();
        var trade = trades.peek();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks(0)).isEqualTo(ticks(200.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(1);
        assertThat(trade.buyOrderId(0)).isEqualTo(2);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE); // asks is empty
        assertThat(book.bestBid()).isEqualTo(ticks(201.02)); // bids is empty
        assertThat(book.bestBidOrderQuantity()).isEqualTo(100); // bids is empty
    }

    @Test
    void shouldNotMatchAndRestingWhenSellPriceIsGreaterThanBestBids() {
        engine.publishOrder(1, 100, 0, ticks(199.98), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 199.98
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
        sleep(50);
        assertThat(trades).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(200.02));
        assertThat(book.bestBid()).isEqualTo(ticks(199.98));
    }

    @Test
    void shouldMatchAndTradeWhenSellPriceIsSmallerThanOrEqualToBestBids() {
        engine.publishOrder(1, 100, 0, ticks(201.02), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 199.98
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
        sleep(50);
        var trade = trades.peek();
        assertThat(trade).isNotNull();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks(0)).isEqualTo(ticks(201.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(2);
        assertThat(trade.buyOrderId(0)).isEqualTo(1);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE); // asks is empty
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE); // bids is empty
    }

    @Test
    void shouldTradeAndAddSellOrderWhenPartialExecuted() {
        engine.publishOrder(1, 100, 0, ticks(201.02), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 199.98
        engine.publishOrder(2, 200, 0, ticks(200.02), 150, Side.SELL, OrderAction.NEW);  // SELL 100 @ 200.02
        sleep(50);
        var trade = trades.peek();
        assertThat(trade).isNotNull();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks(0)).isEqualTo(ticks(201.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(2);
        assertThat(trade.buyOrderId(0)).isEqualTo(1);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(200.02)); // asks is empty
        assertThat(book.bestAskOrderQuantity()).isEqualTo(50); // asks is empty
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE); // bids is empty
    }

    @Test
    void shouldCancelSelfTrade() {
        engine.publishOrder(2, 100, 0, ticks(199.98), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 199.98
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.BUY, OrderAction.NEW);  // BUY 100 @ 200.02
        sleep(50);
        assertThat(trades).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(199.98));
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void rejectsSettingUpABookWhileRunning() {
        assertThatThrownBy(() -> engine.setUpOrderBook(0, ticks(195.00)))
                .isSameAs(MatchingEngine.CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING);
    }

    @Test
    void routesTradeLogsToTheInjectedLogger() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);  // rests
        engine.publishOrder(2, 200, 0, ticks(201.02), 100, Side.BUY, OrderAction.NEW);  // fills order 1
        sleep(50);

        assertThat(logger.calls)
                .anyMatch(call -> call.equals("logOrderNew seq=0 orderId=1"))
                .anyMatch(call -> call.startsWith("logExecution ") && call.contains("orderId=1"));
    }

    private static final class RecordingLogger implements TradeLogger {
        private final List<String> calls = new CopyOnWriteArrayList<>();

        @Override
        public boolean logExecution(long seq, long orderId, long price, long quantity) {
            calls.add("logExecution seq=" + seq + " orderId=" + orderId);
            return true;
        }

        @Override
        public boolean logSelfTradeRejected(long seq, long incomingOrderId, long restingOrderId, long clientId) {
            calls.add("logSelfTradeRejected");
            return true;
        }

        @Override
        public boolean logOrderCancelled(long seq, long orderId, long reasonCode) {
            calls.add("logOrderCancelled");
            return true;
        }

        @Override
        public boolean logOrderNew(long seq, long orderId, long price, long quantity) {
            calls.add("logOrderNew seq=" + seq + " orderId=" + orderId);
            return true;
        }

        @Override
        public boolean logOrderModified(long seq, long orderId, long price, long quantity) {
            calls.add("logOrderModified seq=" + seq + " orderId=" + orderId);
            return true;
        }

        @Override
        public int drainLogs() {
            return 0;
        }

        @Override
        public long getDroppedLogCount() {
            return 0;
        }

        @Override
        public void start() {
        }

        @Override
        public void shutDown() {
        }
    }

    @Test
    void shouldPartialExecuteAndCancelSelfTrade() {
        engine.publishOrder(1, 101, 0, ticks(199.92), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 199.92
        engine.publishOrder(2, 100, 0, ticks(199.98), 100, Side.SELL, OrderAction.NEW);  // SELL 100 @ 199.98
        engine.publishOrder(3, 100, 0, ticks(200.02), 200, Side.BUY, OrderAction.NEW);  // BUY 100 @ 200.02
        sleep(50);
        var trade = trades.peek();
        assertThat(trade).isNotNull();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks(0)).isEqualTo(ticks(199.92));
        assertThat(trade.sellOrderId(0)).isEqualTo(1);
        assertThat(trade.buyOrderId(0)).isEqualTo(3);
        assertThat(trade.filledQty(0)).isEqualTo(100);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(199.98));
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }
}