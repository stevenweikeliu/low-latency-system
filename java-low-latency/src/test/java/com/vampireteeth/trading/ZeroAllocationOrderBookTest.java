package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;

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
}
