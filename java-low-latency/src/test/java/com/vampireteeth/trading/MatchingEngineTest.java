package com.vampireteeth.trading;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Queue;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;

class MatchingEngineTest {

    private MatchingEngine engine;
    private Queue<OrderEvent> trades;

    @BeforeEach
    void setUp() throws Exception {
        trades = new ArrayDeque<>();
        engine = new MatchingEngine(1024, this::enqueue);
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
            if (event.filledQty()[i] > 0) {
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
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, 1, 0);  // SELL 100 @ 200.02
        engine.publishOrder(2, 200, 0, ticks(199.98), 100, 0, 0);  // BUY 100 @ 199.98
        sleep(50);
        assertThat(trades).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(200.02));
        assertThat(book.bestBid()).isEqualTo(ticks(199.98));
    }

    @Test
    void shouldMatchAndTradeWhenBuyPriceIsGreaterThanOrEqualToBestAsks() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, 1, 0);  // SELL 100 @ 200.02
        engine.publishOrder(2, 200, 0, ticks(201.02), 100, 0, 0);  // BUY 100 @ 201.02
        sleep(50);
        assertThat(trades).isNotEmpty();
        var trade = trades.peek();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks()[0]).isEqualTo(ticks(200.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(1);
        assertThat(trade.buyOrderId(0)).isEqualTo(2);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE); // asks is empty
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE); // bids is empty
    }

    @Test
    void shouldTradeAndBuyOrderWhenPatialExecuted() {
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, 1, 0);  // SELL 100 @ 200.02
        engine.publishOrder(2, 200, 0, ticks(201.02), 200, 0, 0);  // BUY 100 @ 201.02
        sleep(50);
        assertThat(trades).isNotEmpty();
        var trade = trades.peek();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks()[0]).isEqualTo(ticks(200.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(1);
        assertThat(trade.buyOrderId(0)).isEqualTo(2);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE); // asks is empty
        assertThat(book.bestBid()).isEqualTo(ticks(201.02)); // bids is empty
        assertThat(book.bestBidOrderQuantity()).isEqualTo(100); // bids is empty
    }

    @Test
    void shouldNotMatchAndRestingWhenSellPriceIsGreaterThanBestBids() {
        engine.publishOrder(1, 100, 0, ticks(199.98), 100, 0, 0);  // BUY 100 @ 199.98
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, 1, 0);  // SELL 100 @ 200.02
        sleep(50);
        assertThat(trades).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(200.02));
        assertThat(book.bestBid()).isEqualTo(ticks(199.98));
    }

    @Test
    void shouldMatchAndTradeWhenSellPriceIsSmallerThanOrEqualToBestBids() {
        engine.publishOrder(1, 100, 0, ticks(201.02), 100, 0, 0);  // BUY 100 @ 199.98
        engine.publishOrder(2, 200, 0, ticks(200.02), 100, 1, 0);  // SELL 100 @ 200.02
        sleep(50);
        var trade = trades.peek();
        assertThat(trade).isNotNull();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks()[0]).isEqualTo(ticks(201.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(2);
        assertThat(trade.buyOrderId(0)).isEqualTo(1);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE); // asks is empty
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE); // bids is empty
    }

    @Test
    void shouldTradeAndAddSellOrderWhenPartialExecuted() {
        engine.publishOrder(1, 100, 0, ticks(201.02), 100, 0, 0);  // BUY 100 @ 199.98
        engine.publishOrder(2, 200, 0, ticks(200.02), 150, 1, 0);  // SELL 100 @ 200.02
        sleep(50);
        var trade = trades.peek();
        assertThat(trade).isNotNull();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks()[0]).isEqualTo(ticks(201.02));
        assertThat(trade.sellOrderId(0)).isEqualTo(2);
        assertThat(trade.buyOrderId(0)).isEqualTo(1);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(200.02)); // asks is empty
        assertThat(book.bestAskOrderQuantity()).isEqualTo(50); // asks is empty
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE); // bids is empty
    }

    @Test
    void shouldCancelSelfTrade() {
        engine.publishOrder(2, 100, 0, ticks(199.98), 100, 1, 0);  // SELL 100 @ 199.98
        engine.publishOrder(1, 100, 0, ticks(200.02), 100, 0, 0);  // BUY 100 @ 200.02
        sleep(50);
        assertThat(trades).isEmpty();
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(199.98));
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void shouldPartialExecuteAndCancelSelfTrade() {
        engine.publishOrder(1, 101, 0, ticks(199.92), 100, 1, 0);  // SELL 100 @ 199.92
        engine.publishOrder(2, 100, 0, ticks(199.98), 100, 1, 0);  // SELL 100 @ 199.98
        engine.publishOrder(3, 100, 0, ticks(200.02), 200, 0, 0);  // BUY 100 @ 200.02
        sleep(50);
        var trade = trades.peek();
        assertThat(trade).isNotNull();
        assertThat(trade.symbolId()).isEqualTo(0);
        assertThat(trade.executedPriceTicks()[0]).isEqualTo(ticks(199.92));
        assertThat(trade.sellOrderId(0)).isEqualTo(1);
        assertThat(trade.buyOrderId(0)).isEqualTo(3);
        assertThat(trade.filledQty()[0]).isEqualTo(100);
        var book = engine.getBook(0);
        assertThat(book.bestAsk()).isEqualTo(ticks(199.98));
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }
}