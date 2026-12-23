package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ZeroAllocationOrderBookTest {

    @Test
    void bestAskAtPriceIndexZeroIsVisible() {
        var book = new ZeroAllocationOrderBook(0);

        book.insertNewOrder(1, 100, 0, 25, 0, Side.SELL);

        assertThat(book.bestAsk()).isZero();
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskClientId()).isEqualTo(100);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(25);
        assertThat(book.bestAskPriceTicks()).isZero();
    }

    @Test
    void bestBidAtPriceIndexZeroIsVisible() {
        var book = new ZeroAllocationOrderBook(0);

        book.insertNewOrder(1, 100, 0, 25, 0, Side.BUY);

        assertThat(book.bestBid()).isZero();
        assertThat(book.bestBidOrderId()).isEqualTo(1);
        assertThat(book.bestBidClientId()).isEqualTo(100);
        assertThat(book.bestBidOrderQuantity()).isEqualTo(25);
        assertThat(book.bestBidPriceTicks()).isZero();
    }

    @Test
    void bestAskLevelExposesTheHeadOrderAtTheBestPrice() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_100, 20, 0, Side.SELL);

        PriceLevel level = book.bestAskLevel();

        assertThat(level).isNotNull();
        assertThat(level.getPriceTicks()).isEqualTo(2_000_000);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadClientId()).isEqualTo(100);
        assertThat(level.peekHeadQuantity()).isEqualTo(10);
    }

    @Test
    void bestBidLevelExposesTheHeadOrderAtTheBestPrice() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        book.insertNewOrder(1, 100, 1_999_800, 10, 0, Side.BUY);
        book.insertNewOrder(2, 200, 1_999_700, 20, 0, Side.BUY);

        PriceLevel level = book.bestBidLevel();

        assertThat(level).isNotNull();
        assertThat(level.getPriceTicks()).isEqualTo(1_999_800);
        assertThat(level.peekHeadOrderId()).isEqualTo(1);
        assertThat(level.peekHeadClientId()).isEqualTo(100);
        assertThat(level.peekHeadQuantity()).isEqualTo(10);
    }

    @Test
    void bestLevelsAreNullWhenTheBookIsEmpty() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        assertThat(book.bestAskLevel()).isNull();
        assertThat(book.bestBidLevel()).isNull();
    }

    @Test
    void ordersAtTheSamePriceShareOnePriceLevel() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);

        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(2);
    }

    @Test
    void bestAskFallsBackToTheNextLevelWhenTheBestLevelIsFilled() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_100, 20, 0, Side.SELL);

        book.updateBestAsk(0);

        assertThat(book.bestAsk()).isEqualTo(2_000_100);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(20);
    }

    @Test
    void bestBidFallsBackToTheNextLevelWhenTheBestLevelIsFilled() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        book.insertNewOrder(1, 100, 1_999_800, 10, 0, Side.BUY);
        book.insertNewOrder(2, 200, 1_999_700, 20, 0, Side.BUY);

        book.updateBestBid(0);

        assertThat(book.bestBid()).isEqualTo(1_999_700);
        assertThat(book.bestBidOrderId()).isEqualTo(2);
        assertThat(book.bestBidOrderQuantity()).isEqualTo(20);
    }

    @Test
    void partialFillKeepsTheSameBestLevelWithTheRemainingQuantity() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);

        book.updateBestAsk(4);

        assertThat(book.bestAsk()).isEqualTo(2_000_000);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskOrderQuantity()).isEqualTo(4);
    }

    @Test
    void findOrderReturnsMinusOneForAnUnknownOrder() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));

        assertThat(book.findOrder(42)).isEqualTo(-1);
    }

    @Test
    void findOrderLocatesInsertedOrdersOnBothSides() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 1_999_800, 20, 0, Side.BUY);

        long sellLocation = book.findOrder(1);
        long buyLocation = book.findOrder(2);

        assertThat(sellLocation).isNotEqualTo(-1);
        assertThat(book.orderSide(sellLocation)).isEqualTo(Side.SELL);
        assertThat(book.orderPrice(sellLocation)).isEqualTo(2_000_000);
        assertThat(book.orderQuantity(sellLocation)).isEqualTo(10);
        assertThat(buyLocation).isNotEqualTo(-1);
        assertThat(book.orderSide(buyLocation)).isEqualTo(Side.BUY);
        assertThat(book.orderPrice(buyLocation)).isEqualTo(1_999_800);
        assertThat(book.orderQuantity(buyLocation)).isEqualTo(20);
    }

    @Test
    void cancelOrderRemovesHeadAndPreservesFifo() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_000, 30, 0, Side.SELL);

        assertThat(book.cancelOrder(1)).isTrue();

        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(2);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(50);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
    }

    @Test
    void cancelOrderRemovesMiddleAndPreservesFifo() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_000, 30, 0, Side.SELL);

        assertThat(book.cancelOrder(2)).isTrue();

        assertThat(book.findOrder(2)).isEqualTo(-1);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(2);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(40);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        book.updateBestAsk(0);
        assertThat(book.bestAskOrderId()).isEqualTo(3);
    }

    @Test
    void cancelOrderRemovesTailAndPreservesFifo() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_000, 30, 0, Side.SELL);

        assertThat(book.cancelOrder(3)).isTrue();

        assertThat(book.findOrder(3)).isEqualTo(-1);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(2);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(30);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        book.updateBestAsk(0);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
    }

    @Test
    void cancellingTheOnlyAskOrderReleasesTheLevel() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);

        assertThat(book.cancelOrder(1)).isTrue();

        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestAskLevel()).isNull();
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        assertThat(book.findOrder(2)).isNotEqualTo(-1);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
    }

    @Test
    void cancellingTheOnlyBidOrderReleasesTheLevel() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 1_999_800, 10, 0, Side.BUY);

        assertThat(book.cancelOrder(1)).isTrue();

        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestBidLevel()).isNull();
        assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void fullFillThroughUpdateBestAskRemovesTheOrderFromTheIndex() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);

        book.updateBestAsk(0);

        assertThat(book.findOrder(1)).isEqualTo(-1);
    }

    @Test
    void fullFillThroughUpdateBestBidRemovesTheOrderFromTheIndex() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 1_999_800, 10, 0, Side.BUY);

        book.updateBestBid(0);

        assertThat(book.findOrder(1)).isEqualTo(-1);
    }

    @Test
    void partialFillKeepsTheIndexLocationAndUpdatesQuantity() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        long location = book.findOrder(1);

        book.updateBestAsk(4);

        assertThat(book.findOrder(1)).isEqualTo(location);
        assertThat(book.orderQuantity(location)).isEqualTo(4);
    }

    @Test
    void updateOrderQuantityChangesQuantityWithoutChangingLocation() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_000, 30, 0, Side.SELL);
        long location = book.findOrder(2);

        book.updateOrderQuantity(location, 5);

        assertThat(book.findOrder(2)).isEqualTo(location);
        assertThat(book.orderQuantity(location)).isEqualTo(5);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(45);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
    }

    @Test
    void moveOrderToTailPreservesLocationAndChangesFifoOrder() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_000, 30, 0, Side.SELL);
        long location = book.findOrder(2);

        book.moveOrderToTail(location);

        assertThat(book.findOrder(2)).isEqualTo(location);
        assertThat(book.orderQuantity(location)).isEqualTo(20);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        book.updateBestAsk(0);
        assertThat(book.bestAskOrderId()).isEqualTo(3);
    }

    @Test
    void cancelOrderAtRemovesTheKnownOrderAndPreservesFifo() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_000, 30, 0, Side.SELL);
        long location = book.findOrder(2);

        assertThat(book.cancelOrderAt(2, location)).isTrue();

        assertThat(book.findOrder(2)).isEqualTo(-1);
        assertThat(book.findOrder(1)).isNotEqualTo(-1);
        assertThat(book.findOrder(3)).isNotEqualTo(-1);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(2);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(40);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
    }

    @Test
    void cancelOrderAtRejectsAStaleLocationWithoutTouchingTheReusedSlot() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        long staleLocation = book.findOrder(1);
        assertThat(book.cancelOrderAt(1, staleLocation)).isTrue();
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);

        assertThat(book.cancelOrderAt(1, staleLocation)).isFalse();

        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.findOrder(2)).isNotEqualTo(-1);
        assertThat(book.bestAskOrderId()).isEqualTo(2);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(1);
    }

    @Test
    void cancellingAnUnknownOrderLeavesTheBookUnchanged() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);
        long location = book.findOrder(1);

        assertThat(book.cancelOrder(999)).isFalse();

        assertThat(book.findOrder(1)).isEqualTo(location);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(1);
    }

    @Test
    void cancelThenInsertReusesSlotAndIndexesTheNewOrder() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL);

        assertThat(book.cancelOrder(1)).isTrue();
        book.insertNewOrder(2, 200, 2_000_000, 20, 0, Side.SELL);

        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.findOrder(2)).isNotEqualTo(-1);
        assertThat(book.orderQuantity(book.findOrder(2))).isEqualTo(20);
    }

    @Test
    void duplicateActiveOrderIdDoesNotOverwriteTheIndexEntry() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        assertThat(book.insertNewOrder(1, 100, 2_000_000, 10, 0, Side.SELL)).isTrue();
        long firstLocation = book.findOrder(1);

        assertThat(book.insertNewOrder(1, 200, 2_000_100, 20, 0, Side.SELL)).isFalse();

        assertThat(book.findOrder(1)).isEqualTo(firstLocation);
        assertThat(book.orderPrice(firstLocation)).isEqualTo(2_000_000);
        assertThat(book.orderQuantity(firstLocation)).isEqualTo(10);
        assertThat(book.bestAsk()).isEqualTo(2_000_000);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(1);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(10);
    }

    @Test
    void insertNewOrderReportsFailureWhenTheLevelIsFull() {
        var book = new ZeroAllocationOrderBook(ticks(195.00));
        for (long orderId = 1; orderId <= 512; orderId++) {
            assertThat(book.insertNewOrder(orderId, 100, 2_000_000, 1, orderId, Side.SELL))
                    .isTrue();
        }

        assertThat(book.insertNewOrder(513, 100, 2_000_000, 100, 513, Side.SELL)).isFalse();

        assertThat(book.findOrder(513)).isEqualTo(-1);
        assertThat(book.bestAskLevel().getOrderCount()).isEqualTo(512);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(512);
    }

    @Test
    void priceRangeCheckRejectsPricesThatWrapAcrossTheLongRange() {
        long min = ticks(195.00);
        var book = new ZeroAllocationOrderBook(min);

        assertThat(book.priceRangeCheck(min, Side.BUY)).isTrue();
        assertThat(book.priceRangeCheck(min + 262_143, Side.SELL)).isTrue();
        assertThat(book.priceRangeCheck(min - 1, Side.BUY)).isFalse();
        assertThat(book.priceRangeCheck(min + 262_144, Side.SELL)).isFalse();
        assertThat(book.priceRangeCheck(min + (1L << 32), Side.BUY)).isFalse();
        assertThat(book.priceRangeCheck(min - (1L << 32), Side.SELL)).isFalse();
    }

    @Test
    void insertNewOrderRejectsAPriceThatWrapsAcrossTheLongRange() {
        long min = ticks(195.00);
        var book = new ZeroAllocationOrderBook(min);

        assertThatThrownBy(() -> book.insertNewOrder(1, 100, min + (1L << 32), 10, 0, Side.SELL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(book.bestAskLevel()).isNull();
        assertThat(book.findOrder(1)).isEqualTo(-1);
    }

    @Test
    void failedSideLevelLimitDoesNotLeakAPoolIndex() {
        long min = ticks(195.00);
        var book = new ZeroAllocationOrderBook(min);
        for (int i = 0; i < 4096; i++) {
            assertThat(book.insertNewOrder(i + 1, 100, min + i, 1, i, Side.SELL)).isTrue();
        }

        assertThatThrownBy(() -> book.insertNewOrder(5_000, 100, min + 4096, 1, 0, Side.SELL))
                .isSameAs(OrderBook.ASK_PRICE_ARRAY_FULL);

        for (int i = 0; i < 4096; i++) {
            assertThat(book.insertNewOrder(10_000 + i, 100, min + 10_000 + i, 1, i, Side.BUY))
                    .isTrue();
        }
    }
}
