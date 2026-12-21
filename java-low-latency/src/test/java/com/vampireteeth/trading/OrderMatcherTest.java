package com.vampireteeth.trading;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;

class OrderMatcherTest {

    private final OrderMatcher matcher = new OrderMatcher();
    private ZeroAllocationOrderBook book;

    @BeforeEach
    void setUp() {
        book = new ZeroAllocationOrderBook(ticks(195.00));
    }

    private static OrderEvent newOrder(long orderId, long clientId, int side, long price, long quantity) {
        OrderEvent event = new OrderEvent();
        event.reset();
        event.orderId = orderId;
        event.clientId = clientId;
        event.symbolId = 0;
        event.priceTicks = price;
        event.quantity = quantity;
        event.side = side;
        event.action = OrderAction.NEW;
        event.seq = orderId;
        return event;
    }

    @Test
    void restsANonCrossingBuyOrder() {
        OrderEvent buy = newOrder(1, 100, Side.BUY, 1_999_800, 100);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(book.bestBid()).isEqualTo(1_999_800);
        assertThat(book.bestBidOrderId()).isEqualTo(1);
        assertThat(book.bestBidClientId()).isEqualTo(100);
        assertThat(book.bestBidOrderQuantity()).isEqualTo(100);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void restsANonCrossingSellOrder() {
        OrderEvent sell = newOrder(1, 100, Side.SELL, 2_000_200, 100);

        matcher.match(book, sell);

        assertThat(sell.resultCount()).isEqualTo(1);
        assertThat(sell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(book.bestAsk()).isEqualTo(2_000_200);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskClientId()).isEqualTo(100);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void crossingBuyFillsAtTheRestingAskPriceAndClearsBothSides() {
        matcher.match(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent buy = newOrder(2, 200, Side.BUY, 2_010_200, 100);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
        assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_200);
        assertThat(buy.filledQty(0)).isEqualTo(100);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.restingOrderClientId(0)).isEqualTo(100);
        assertThat(buy.sellOrderId(0)).isEqualTo(1);
        assertThat(buy.buyOrderId(0)).isEqualTo(2);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void crossingSellFillsAtTheRestingBidPriceAndClearsBothSides() {
        matcher.match(book, newOrder(1, 100, Side.BUY, 2_010_200, 100));
        OrderEvent sell = newOrder(2, 200, Side.SELL, 2_000_200, 100);

        matcher.match(book, sell);

        assertThat(sell.resultCount()).isEqualTo(1);
        assertThat(sell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
        assertThat(sell.executedPriceTicks(0)).isEqualTo(2_010_200);
        assertThat(sell.filledQty(0)).isEqualTo(100);
        assertThat(sell.restingOrderId(0)).isEqualTo(1);
        assertThat(sell.sellOrderId(0)).isEqualTo(2);
        assertThat(sell.buyOrderId(0)).isEqualTo(1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void partialBuyFillRestsTheResidualOnTheBid() {
        matcher.match(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent buy = newOrder(2, 200, Side.BUY, 2_010_200, 200);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(2);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
        assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_200);
        assertThat(buy.filledQty(0)).isEqualTo(100);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
        assertThat(book.bestBid()).isEqualTo(2_010_200);
        assertThat(book.bestBidOrderId()).isEqualTo(2);
        assertThat(book.bestBidClientId()).isEqualTo(200);
        assertThat(book.bestBidOrderQuantity()).isEqualTo(100);
    }

    @Test
    void partialSellFillRestsTheResidualOnTheAsk() {
        matcher.match(book, newOrder(1, 100, Side.BUY, 2_010_200, 100));
        OrderEvent sell = newOrder(2, 200, Side.SELL, 2_000_200, 150);

        matcher.match(book, sell);

        assertThat(sell.resultCount()).isEqualTo(2);
        assertThat(sell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
        assertThat(sell.executedPriceTicks(0)).isEqualTo(2_010_200);
        assertThat(sell.filledQty(0)).isEqualTo(100);
        assertThat(sell.restingOrderId(0)).isEqualTo(1);
        assertThat(sell.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(2_000_200);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
        assertThat(book.bestAskClientId()).isEqualTo(200);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(50);
    }

    @Test
    void selfTradeRejectsTheAggressorAndLeavesTheRestingOrderUntouched() {
        matcher.match(book, newOrder(1, 100, Side.SELL, 1_999_800, 100));
        OrderEvent buy = newOrder(2, 100, Side.BUY, 2_000_200, 100);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
        assertThat(book.bestAsk()).isEqualTo(1_999_800);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void partialFillThenSelfTradeCancelsTheRestingResidual() {
        matcher.match(book, newOrder(1, 101, Side.SELL, 1_999_200, 100));
        matcher.match(book, newOrder(2, 100, Side.SELL, 1_999_800, 100));
        OrderEvent buy = newOrder(3, 100, Side.BUY, 2_000_200, 200);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(2);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
        assertThat(buy.executedPriceTicks(0)).isEqualTo(1_999_200);
        assertThat(buy.filledQty(0)).isEqualTo(100);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
        assertThat(book.bestAsk()).isEqualTo(1_999_800);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void rejectsAnOrderOutsideThePriceRange() {
        OrderEvent buy = newOrder(1, 100, Side.BUY, 1_900_000, 100);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PRICE_REJECTED);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void walksMultiplePriceLevelsInPriceOrder() {
        matcher.match(book, newOrder(1, 100, Side.SELL, 2_000_000, 50));
        matcher.match(book, newOrder(2, 200, Side.SELL, 2_000_200, 50));
        OrderEvent buy = newOrder(3, 300, Side.BUY, 2_000_200, 100);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(2);
        assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_000);
        assertThat(buy.filledQty(0)).isEqualTo(50);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.executedPriceTicks(1)).isEqualTo(2_000_200);
        assertThat(buy.filledQty(1)).isEqualTo(50);
        assertThat(buy.restingOrderId(1)).isEqualTo(2);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void fillsOrdersAtTheSamePriceInFifoOrder() {
        matcher.match(book, newOrder(1, 100, Side.SELL, 2_000_200, 50));
        matcher.match(book, newOrder(2, 200, Side.SELL, 2_000_200, 50));
        OrderEvent buy = newOrder(3, 300, Side.BUY, 2_000_200, 100);

        matcher.match(book, buy);

        assertThat(buy.resultCount()).isEqualTo(2);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.filledQty(0)).isEqualTo(50);
        assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_200);
        assertThat(buy.restingOrderId(1)).isEqualTo(2);
        assertThat(buy.filledQty(1)).isEqualTo(50);
        assertThat(buy.executedPriceTicks(1)).isEqualTo(2_000_200);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void cancelMarksTheEventCancelled() {
        OrderEvent cancel = newOrder(1, 100, Side.SELL, 2_000_200, 100);
        cancel.action = OrderAction.CANCEL;

        matcher.match(book, cancel);

        assertThat(cancel.resultCount()).isEqualTo(1);
        assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    }
}
