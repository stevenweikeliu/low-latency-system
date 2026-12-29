package com.vampireteeth.trading;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;

class OrderModifierTest {

    private final OrderMatcher matcher = new OrderMatcher();
    private final OrderModifier modifier = new OrderModifier(matcher);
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

    private static OrderEvent modifyOrder(long orderId, long clientId, int side, long price, long quantity) {
        OrderEvent event = newOrder(orderId, clientId, side, price, quantity);
        event.action = OrderAction.MODIFY;
        return event;
    }

    @Test
    void modifyLowerQuantityUpdatesInPlaceAndKeepsPriority() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, 40);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_MODIFIED);
        assertThat(modify.remainingQty()).isEqualTo(40);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.orderQuantity(book.findOrder(1))).isEqualTo(40);

        OrderEvent buy = newOrder(3, 300, Side.BUY, 2_000_200, 140);
        matcher.matchNew(book, buy);

        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.filledQty(0)).isEqualTo(40);
        assertThat(buy.restingOrderId(1)).isEqualTo(2);
        assertThat(buy.filledQty(1)).isEqualTo(100);
    }

    @Test
    void modifyHigherQuantityMovesToTailWithoutMatching() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, 150);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(2);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(modify.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(modify.remainingQty()).isEqualTo(150);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
        assertThat(book.orderQuantity(book.findOrder(1))).isEqualTo(150);

        OrderEvent buy = newOrder(3, 300, Side.BUY, 2_000_200, 250);
        matcher.matchNew(book, buy);

        assertThat(buy.restingOrderId(0)).isEqualTo(2);
        assertThat(buy.filledQty(0)).isEqualTo(100);
        assertThat(buy.restingOrderId(1)).isEqualTo(1);
        assertThat(buy.filledQty(1)).isEqualTo(150);
    }

    @Test
    void modifyEqualQuantityRejectsWithoutChangingTheBook() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, 100);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(modify.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    }

    @Test
    void modifyRejectsAnUnknownOrder() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(99, 200, Side.SELL, 2_000_200, 50);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(modify.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    }

    @Test
    void modifyZeroQuantityRejectsWithoutChangingTheBook() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, 0);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(modify.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    }

    @Test
    void modifyNegativeQuantityRejectsWithoutChangingTheBook() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, -5);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(modify.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    }

    @Test
    void modifyOutOfRangePriceLeavesTheOldOrderUntouched() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 1_900_000, 50);

        modifier.modify(book, modify);

        long location = book.findOrder(1);
        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(modify.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.PRICE_OUT_OF_RANGE);
        assertThat(location).isNotEqualTo(-1);
        assertThat(book.orderPrice(location)).isEqualTo(2_000_200);
        assertThat(book.orderQuantity(location)).isEqualTo(100);
        assertThat(book.bestAsk()).isEqualTo(2_000_200);
    }

    @Test
    void modifyPriceChangeMatchesAndRestsTheResidualAtTheTail() {
        matcher.matchNew(book, newOrder(10, 100, Side.SELL, 2_000_200, 100));
        matcher.matchNew(book, newOrder(20, 200, Side.BUY, 1_999_800, 40));
        OrderEvent modify = modifyOrder(10, 100, Side.SELL, 1_999_800, 100);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(3);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(modify.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
        assertThat(modify.executedPriceTicks(1)).isEqualTo(1_999_800);
        assertThat(modify.filledQty(1)).isEqualTo(40);
        assertThat(modify.restingOrderId(1)).isEqualTo(20);
        assertThat(modify.resultType(2)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(modify.remainingQty()).isEqualTo(60);
        assertThat(book.findOrder(20)).isEqualTo(-1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(1_999_800);
        assertThat(book.bestAskOrderId()).isEqualTo(10);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(60);
    }

    @Test
    void modifyPriceChangeCanFullyExecute() {
        matcher.matchNew(book, newOrder(10, 100, Side.SELL, 2_000_200, 100));
        matcher.matchNew(book, newOrder(20, 200, Side.BUY, 1_999_800, 100));
        OrderEvent modify = modifyOrder(10, 100, Side.SELL, 1_999_800, 100);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(2);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(modify.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
        assertThat(modify.executedPriceTicks(1)).isEqualTo(1_999_800);
        assertThat(modify.filledQty(1)).isEqualTo(100);
        assertThat(modify.restingOrderId(1)).isEqualTo(20);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void modifySideChangeRunsNormalMatching() {
        matcher.matchNew(book, newOrder(1, 100, Side.BUY, 1_999_800, 100));
        matcher.matchNew(book, newOrder(2, 200, Side.BUY, 1_999_000, 50));
        OrderEvent modify = modifyOrder(2, 200, Side.SELL, 1_999_800, 100);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(2);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(modify.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
        assertThat(modify.executedPriceTicks(1)).isEqualTo(1_999_800);
        assertThat(modify.filledQty(1)).isEqualTo(100);
        assertThat(modify.restingOrderId(1)).isEqualTo(1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void modifyPriceChangeStopsAtTheResultCapWithoutMutatingBeyondRecordedResults() {
        for (long orderId = 1; orderId <= 16; orderId++) {
            matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
        }
        matcher.matchNew(book, newOrder(100, 900, Side.BUY, 1_999_000, 100));
        OrderEvent modify = modifyOrder(100, 900, Side.BUY, 2_000_200, 100);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(16);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(modify.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
        assertThat(modify.remainingQty()).isEqualTo(85);
        assertThat(book.findOrder(100)).isEqualTo(-1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAskOrderId()).isEqualTo(16);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(1);
    }

    @Test
    void modifyPriceChangeSelfTradeCancelsWithoutRestingAResidual() {
        matcher.matchNew(book, newOrder(1, 200, Side.SELL, 1_999_800, 100));
        matcher.matchNew(book, newOrder(2, 200, Side.BUY, 1_999_000, 100));
        OrderEvent modify = modifyOrder(2, 200, Side.BUY, 1_999_800, 100);

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(2);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(modify.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
        assertThat(book.findOrder(2)).isEqualTo(-1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    }

    @Test
    void modifyWithMarketOrderTypeRejectsWithoutCancellingTheRestingOrder() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, 50);
        modify.orderType = OrderType.MARKET;

        modifier.modify(book, modify);

        assertThat(modify.resultCount()).isEqualTo(1);
        assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(modify.failureReason(0))
                .isEqualTo(OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE);
        assertThat(book.findOrder(1)).isNotEqualTo(-1);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    }
}
