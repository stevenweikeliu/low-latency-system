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

    private static OrderEvent marketOrder(long orderId, long clientId, int side, long quantity) {
        OrderEvent event = newOrder(orderId, clientId, side, 0L, quantity);
        event.orderType = OrderType.MARKET;
        return event;
    }

    @Test
    void restsANonCrossingBuyOrder() {
        OrderEvent buy = newOrder(1, 100, Side.BUY, 1_999_800, 100);

        matcher.matchNew(book, buy);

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

        matcher.matchNew(book, sell);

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
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent buy = newOrder(2, 200, Side.BUY, 2_010_200, 100);

        matcher.matchNew(book, buy);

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
        matcher.matchNew(book, newOrder(1, 100, Side.BUY, 2_010_200, 100));
        OrderEvent sell = newOrder(2, 200, Side.SELL, 2_000_200, 100);

        matcher.matchNew(book, sell);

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
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
        OrderEvent buy = newOrder(2, 200, Side.BUY, 2_010_200, 200);

        matcher.matchNew(book, buy);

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
        matcher.matchNew(book, newOrder(1, 100, Side.BUY, 2_010_200, 100));
        OrderEvent sell = newOrder(2, 200, Side.SELL, 2_000_200, 150);

        matcher.matchNew(book, sell);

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
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 1_999_800, 100));
        OrderEvent buy = newOrder(2, 100, Side.BUY, 2_000_200, 100);

        matcher.matchNew(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.restingOrderClientId(0)).isEqualTo(100);
        assertThat(book.bestAsk()).isEqualTo(1_999_800);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void partialFillThenSelfTradeCancelsTheRestingResidual() {
        matcher.matchNew(book, newOrder(1, 101, Side.SELL, 1_999_200, 100));
        matcher.matchNew(book, newOrder(2, 100, Side.SELL, 1_999_800, 100));
        OrderEvent buy = newOrder(3, 100, Side.BUY, 2_000_200, 200);

        matcher.matchNew(book, buy);

        assertThat(buy.resultCount()).isEqualTo(2);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
        assertThat(buy.executedPriceTicks(0)).isEqualTo(1_999_200);
        assertThat(buy.filledQty(0)).isEqualTo(100);
        assertThat(buy.restingOrderId(0)).isEqualTo(1);
        assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
        assertThat(buy.restingOrderId(1)).isEqualTo(2);
        assertThat(buy.restingOrderClientId(1)).isEqualTo(100);
        assertThat(book.bestAsk()).isEqualTo(1_999_800);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void rejectsADuplicateNewOrderBeforeItCanMatchOrRest() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 10));
        OrderEvent duplicate = newOrder(1, 200, Side.BUY, 2_000_200, 100);

        matcher.matchNew(book, duplicate);

        assertThat(duplicate.resultCount()).isEqualTo(1);
        assertThat(duplicate.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(duplicate.failureReason(0))
                .isEqualTo(OrderEvent.RejectionReason.DUPLICATE_ORDER_ID);
        assertThat(book.findOrder(1)).isNotEqualTo(-1);
        assertThat(book.bestAsk()).isEqualTo(2_000_000);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void rejectsAResidualWhenItsPriceLevelIsFull() {
        for (long orderId = 1; orderId <= 512; orderId++) {
            assertThat(book.insertNewOrder(orderId, 100, 1_999_800, 1, orderId, Side.BUY))
                    .isTrue();
        }
        OrderEvent buy = newOrder(1_000, 200, Side.BUY, 1_999_800, 100);

        matcher.matchNew(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(buy.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.PRICE_LEVEL_FULL);
        assertThat(book.findOrder(1_000)).isEqualTo(-1);
        assertThat(book.bestBidLevel().getOrderCount()).isEqualTo(512);
        assertThat(book.bestBidLevel().getTotalVolume()).isEqualTo(512);
    }

    @Test
    void stopsMatchingBeforeAFillWouldExceedTheResultCap() {
        for (long orderId = 1; orderId <= 17; orderId++) {
            matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
        }
        OrderEvent buy = newOrder(1_000, 999, Side.BUY, 2_000_200, 17);

        matcher.matchNew(book, buy);

        assertThat(buy.resultCount()).isEqualTo(16);
        assertThat(buy.remainingQty()).isEqualTo(1);
        assertThat(book.bestAskOrderId()).isEqualTo(17);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(1);
        assertThat(book.findOrder(1_000)).isEqualTo(-1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void doesNotRestAResidualWhenTheResultCapIsAlreadyReached() {
        for (long orderId = 1; orderId <= 16; orderId++) {
            matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
        }
        OrderEvent buy = newOrder(1_000, 999, Side.BUY, 2_000_200, 30);

        matcher.matchNew(book, buy);

        assertThat(buy.resultCount()).isEqualTo(16);
        assertThat(buy.remainingQty()).isEqualTo(14);
        assertThat(book.findOrder(1_000)).isEqualTo(-1);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void rejectsAnOrderWhenNoPriceLevelCanBeAllocated() {
        long min = ticks(195.00);
        for (int i = 0; i < 4096; i++) {
            assertThat(book.insertNewOrder(i + 1, 100, min + i, 1, i, Side.SELL)).isTrue();
        }
        OrderEvent sell = newOrder(5_000, 999, Side.SELL, min + 4096, 10);

        matcher.matchNew(book, sell);

        assertThat(sell.resultCount()).isEqualTo(1);
        assertThat(sell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(sell.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.BOOK_FULL);
        assertThat(book.findOrder(5_000)).isEqualTo(-1);
    }

    @Test
    void rejectsAnOrderOutsideThePriceRange() {
        OrderEvent buy = newOrder(1, 100, Side.BUY, 1_900_000, 100);

        matcher.matchNew(book, buy);

        assertThat(buy.resultCount()).isEqualTo(1);
        assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PRICE_REJECTED);
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void priceRejectionClearsAStaleFailureReasonInAReusedSlot() {
        OrderEvent event = newOrder(1, 100, Side.BUY, 1_900_000, 100);
        event.setRejectedResult(OrderEvent.RejectionReason.INVALID_QUANTITY);
        event.incResultCount();

        event.reset();
        event.orderId = 1;
        event.clientId = 100;
        event.symbolId = 0;
        event.priceTicks = 1_900_000;
        event.quantity = 100;
        event.side = Side.BUY;
        event.action = OrderAction.NEW;
        event.seq = 1;
        matcher.matchNew(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PRICE_REJECTED);
        assertThat(event.failureReason(0)).isZero();
    }

    @Test
    void walksMultiplePriceLevelsInPriceOrder() {
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 50));
        matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 50));
        OrderEvent buy = newOrder(3, 300, Side.BUY, 2_000_200, 100);

        matcher.matchNew(book, buy);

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
        matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 50));
        matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 50));
        OrderEvent buy = newOrder(3, 300, Side.BUY, 2_000_200, 100);

        matcher.matchNew(book, buy);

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
void marketBuySweepsMultipleAsksAndFullyFills() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 60));
    matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 40));
    OrderEvent buy = marketOrder(3, 300, Side.BUY, 100);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(2);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_000);
    assertThat(buy.filledQty(0)).isEqualTo(60);
    assertThat(buy.restingOrderId(0)).isEqualTo(1);
    assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(buy.executedPriceTicks(1)).isEqualTo(2_000_200);
    assertThat(buy.filledQty(1)).isEqualTo(40);
    assertThat(buy.restingOrderId(1)).isEqualTo(2);
    assertThat(buy.remainingQty()).isZero();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void marketSellSweepsMultipleBidsAndFullyFills() {
    matcher.matchNew(book, newOrder(1, 100, Side.BUY, 2_000_200, 50));
    matcher.matchNew(book, newOrder(2, 200, Side.BUY, 2_000_000, 50));
    OrderEvent sell = marketOrder(3, 300, Side.SELL, 100);

    matcher.matchNew(book, sell);

    assertThat(sell.resultCount()).isEqualTo(2);
    assertThat(sell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(sell.executedPriceTicks(0)).isEqualTo(2_000_200);
    assertThat(sell.filledQty(0)).isEqualTo(50);
    assertThat(sell.restingOrderId(0)).isEqualTo(1);
    assertThat(sell.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(sell.executedPriceTicks(1)).isEqualTo(2_000_000);
    assertThat(sell.filledQty(1)).isEqualTo(50);
    assertThat(sell.restingOrderId(1)).isEqualTo(2);
    assertThat(sell.remainingQty()).isZero();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void partialMarketBuyEmitsExecutionsThenTerminalCancel() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 60));
    matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 40));
    OrderEvent buy = marketOrder(3, 300, Side.BUY, 250);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(3);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(2)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(buy.failureReason(2))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(buy.remainingQty()).isEqualTo(150L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void marketOrderWithNoLiquidityCancelsWithFullRemainingQuantity() {
    OrderEvent buy = marketOrder(3, 300, Side.BUY, 120);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(buy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(buy.remainingQty()).isEqualTo(120L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void marketOrderSkipsPriceRangeCheckAndDoesNotRest() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
    OrderEvent buy = marketOrder(2, 200, Side.BUY, 100);
    buy.priceTicks = 1_900_000; // outside the configured price range

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_200);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void marketOrderRejectsDuplicateActiveId() {
    matcher.matchNew(book, newOrder(5, 100, Side.SELL, 2_000_000, 10));
    OrderEvent buy = marketOrder(5, 200, Side.BUY, 10);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(buy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.DUPLICATE_ORDER_ID);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(5);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void newOrderRejectsUnsupportedOrderTypeWithoutMutatingTheBook() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 10));
    OrderEvent buy = newOrder(2, 200, Side.BUY, 2_000_200, 10);
    buy.orderType = 99;

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(buy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void newOrderRejectsNonPositiveQuantityWithoutMutatingTheBook() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 10));
    OrderEvent limitBuy = newOrder(2, 200, Side.BUY, 2_000_200, 0);
    OrderEvent marketSell = marketOrder(3, 300, Side.SELL, -1);

    matcher.matchNew(book, limitBuy);
    matcher.matchNew(book, marketSell);

    assertThat(limitBuy.resultCount()).isEqualTo(1);
    assertThat(limitBuy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(limitBuy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
    assertThat(marketSell.resultCount()).isEqualTo(1);
    assertThat(marketSell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(marketSell.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(1);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void marketOrderStopsOnSelfTradeWithoutExtraCancel() {
    matcher.matchNew(book, newOrder(1, 101, Side.SELL, 1_999_200, 100));
    matcher.matchNew(book, newOrder(2, 100, Side.SELL, 1_999_800, 100));
    OrderEvent buy = marketOrder(3, 100, Side.BUY, 200);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(2);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.executedPriceTicks(0)).isEqualTo(1_999_200);
    assertThat(buy.filledQty(0)).isEqualTo(100);
    assertThat(buy.restingOrderId(0)).isEqualTo(1);
    assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
    assertThat(buy.restingOrderId(1)).isEqualTo(2);
    assertThat(buy.restingOrderClientId(1)).isEqualTo(100);
    assertThat(buy.remainingQty()).isEqualTo(100L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.findOrder(3)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(1_999_800);
    assertThat(book.bestAskOrderId()).isEqualTo(2);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void marketOrderReservesLastResultSlotForTerminalCancel() {
    for (long orderId = 1; orderId <= 17; orderId++) {
        matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
    }
    OrderEvent buy = marketOrder(1_000, 999, Side.BUY, 17);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(16);
    assertThat(buy.resultType(14)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.restingOrderId(14)).isEqualTo(15);
    assertThat(buy.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(buy.failureReason(15))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(buy.remainingQty()).isEqualTo(2L);
    assertThat(book.findOrder(1_000)).isEqualTo(-1);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(16);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(1);
}

@Test
void marketOrderUsesLastResultSlotForAFinalFullFill() {
    for (long orderId = 1; orderId <= 16; orderId++) {
        matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
    }
    OrderEvent buy = marketOrder(1_000, 999, Side.BUY, 16);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(16);
    assertThat(buy.resultType(14)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(buy.restingOrderId(15)).isEqualTo(16);
    assertThat(buy.remainingQty()).isZero();
    assertThat(buy.isCancelled()).isFalse();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(1_000)).isEqualTo(-1);
}

@Test
void marketSelfTradeInLastResultSlotDoesNotAppendCancel() {
    for (long orderId = 1; orderId <= 15; orderId++) {
        matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
    }
    matcher.matchNew(book, newOrder(16, 999, Side.SELL, 2_000_000, 100));
    OrderEvent buy = marketOrder(1_000, 999, Side.BUY, 20);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(16);
    assertThat(buy.resultType(14)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
    assertThat(buy.restingOrderId(15)).isEqualTo(16);
    assertThat(buy.restingOrderClientId(15)).isEqualTo(999);
    assertThat(buy.remainingQty()).isEqualTo(5L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.findOrder(1_000)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(16);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
}
}
