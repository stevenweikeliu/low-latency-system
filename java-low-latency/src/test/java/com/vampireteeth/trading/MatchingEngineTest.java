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
            calls.add("logOrderCancelled seq=" + seq + " orderId=" + orderId + " reason=" + reasonCode);
            return true;
        }

        @Override
        public boolean logOrderNew(long seq, long orderId, long price, long quantity) {
            calls.add("logOrderNew seq=" + seq + " orderId=" + orderId);
            return true;
        }

        @Override
        public boolean logOrderModified(long seq, long orderId, long price, long quantity) {
            calls.add("logOrderModified seq=" + seq + " orderId=" + orderId
                    + " price=" + price + " quantity=" + quantity);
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

    @Test
    void cancelsHeadMiddleAndTailRestingOrders() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        engine.publishOrder(3, 300, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        sleep(50);

        // Remove the middle order; FIFO among the remaining orders must survive.
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, Side.SELL, OrderAction.CANCEL);
        sleep(50);
        var book = engine.getBook(0);
        assertThat(book.findOrder(2)).isEqualTo(-1);
        assertThat(book.bestAskOrderId()).isEqualTo(1);

        engine.publishOrder(4, 400, 0, ticks(200.02), 200, Side.BUY, OrderAction.NEW);
        sleep(50);
        List<String> executions = callsStartingWith("logExecution ");
        assertThat(executions).hasSize(2);
        assertThat(executions.get(0)).contains("orderId=1");
        assertThat(executions.get(1)).contains("orderId=3");
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);

        // Tail then head removal.
        engine.publishOrder(5, 500, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        engine.publishOrder(6, 600, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        sleep(50);
        engine.publishOrder(6, 600, 0, ticks(200.02), 100, Side.SELL, OrderAction.CANCEL);
        sleep(50);
        assertThat(book.bestAskOrderId()).isEqualTo(5);
        assertThat(book.findOrder(6)).isEqualTo(-1);

        engine.publishOrder(5, 500, 0, ticks(200.02), 100, Side.SELL, OrderAction.CANCEL);
        sleep(50);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
        assertThat(book.findOrder(5)).isEqualTo(-1);

        List<String> cancellations = callsStartingWith("logOrderCancelled ");
        assertThat(cancellations).hasSize(3);
        assertThat(cancellations).allSatisfy(call -> assertThat(call).contains("reason=0"));
    }

    @Test
    void modifiesQuantityInPlaceAndMovesIncreasesToTail() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        sleep(50);

        // Decrease keeps priority at head.
        engine.publishOrder(1, 100, 0, ticks(200.02), 40, Side.SELL, OrderAction.MODIFY);
        sleep(50);
        var book = engine.getBook(0);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(40);
        List<String> modified = callsStartingWith("logOrderModified ");
        assertThat(modified).hasSize(1);
        assertThat(modified.get(0))
                .contains("orderId=1")
                .contains("price=" + ticks(200.02))
                .contains("quantity=40");

        engine.publishOrder(3, 300, 0, ticks(200.02), 140, Side.BUY, OrderAction.NEW);
        sleep(50);
        List<String> executions = callsStartingWith("logExecution ");
        assertThat(executions).hasSize(2);
        assertThat(executions.get(0)).contains("orderId=1");
        assertThat(executions.get(1)).contains("orderId=2");
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);

        // Increase gives up priority and moves to the tail without matching.
        engine.publishOrder(10, 1000, 0, ticks(201.00), 100, Side.SELL, OrderAction.NEW);
        engine.publishOrder(11, 1100, 0, ticks(201.00), 100, Side.SELL, OrderAction.NEW);
        sleep(50);
        engine.publishOrder(10, 1000, 0, ticks(201.00), 150, Side.SELL, OrderAction.MODIFY);
        sleep(50);
        assertThat(book.bestAskOrderId()).isEqualTo(11);
        assertThat(book.bestAskPriceTicks()).isEqualTo(ticks(201.00));
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(2);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(250);
        assertThat(book.orderQuantity(book.findOrder(10))).isEqualTo(150);
        assertThat(book.orderQuantity(book.findOrder(11))).isEqualTo(100);
        assertThat(callsStartingWith("logOrderCancelled "))
                .anyMatch(call -> call.contains("orderId=10") && call.contains("reason=0"));

        engine.publishOrder(12, 1200, 0, ticks(201.00), 250, Side.BUY, OrderAction.NEW);
        sleep(50);
        List<String> allExecutions = callsStartingWith("logExecution ");
        assertThat(allExecutions).hasSize(4);
        assertThat(allExecutions.get(2)).contains("orderId=11");
        assertThat(allExecutions.get(3)).contains("orderId=10");
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void modifyPriceChangeTradesRestingOrdersAndRestsResidual() {
        engine.publishOrder(10, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
        engine.publishOrder(20, 200, 0, ticks(199.98), 40, Side.BUY, OrderAction.NEW);
        sleep(50);

        engine.publishOrder(10, 100, 0, ticks(199.98), 100, Side.SELL, OrderAction.MODIFY);
        sleep(50);

        var book = engine.getBook(0);
        assertThat(book.findOrder(20)).isEqualTo(-1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(ticks(199.98));
        assertThat(book.bestAskOrderId()).isEqualTo(10);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(60);
        List<String> executions = callsStartingWith("logExecution ");
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0)).contains("orderId=20");
        assertThat(callsStartingWith("logOrderCancelled "))
                .anyMatch(call -> call.contains("orderId=10") && call.contains("reason=0"));
    }

    @Test
    void rejectedCancelAndModifyWriteNoJournalRecord() {
        engine.publishOrder(99, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.CANCEL);
        engine.publishOrder(98, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.MODIFY);
        sleep(50);

        assertThat(logger.calls).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

@Test
void marketOrderSweepsAsksThenLogsPartialFillsAndTerminalCancel() {
    engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
    engine.publishOrder(2, 200, 0, ticks(200.05), 50, Side.SELL, OrderAction.NEW);
    sleep(50);

    engine.publishMarketOrder(3, 300, 0, 200, Side.BUY);
    sleep(50);

    var book = engine.getBook(0);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);

    List<String> executions = callsStartingWith("logExecution ");
    assertThat(executions).hasSize(2);
    assertThat(executions.get(0)).contains("orderId=1");
    assertThat(executions.get(1)).contains("orderId=2");
    assertThat(callsStartingWith("logOrderCancelled "))
            .anyMatch(call -> call.contains("orderId=3") && call.contains("reason=8"));
    assertThat(callsStartingWith("logOrderNew "))
            .noneMatch(call -> call.contains("orderId=3"));
}

@Test
void zeroLiquidityMarketOrderLogsSingleTerminalCancel() {
    engine.publishOrder(7, 700, 0, 0, 100, Side.SELL, OrderAction.NEW, OrderType.MARKET);
    sleep(50);

    var book = engine.getBook(0);
    assertThat(book.findOrder(7)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(callsStartingWith("logOrderCancelled "))
            .containsExactly("logOrderCancelled seq=0 orderId=7 reason=8");
    assertThat(callsStartingWith("logExecution ")).isEmpty();
    assertThat(callsStartingWith("logOrderNew ")).isEmpty();
}

    private List<String> callsStartingWith(String prefix) {
        return logger.calls.stream().filter(call -> call.startsWith(prefix)).toList();
    }
}