package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PreallocatedExceptionsTest {

    @Test
    void matchingEngineExceptionsArePreallocatedAndStackless() {
        assertThat(MatchingEngine.CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING)
                .hasMessage("Cannot set up order book when running");
        assertThat(MatchingEngine.CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING.getStackTrace()).isEmpty();

        assertThat(MatchingEngine.ORDER_BOOK_NOT_FOUND)
                .hasMessage("Order book not found");
        assertThat(MatchingEngine.ORDER_BOOK_NOT_FOUND.getStackTrace()).isEmpty();
    }

    @Test
    void orderBookRejectionsArePreallocatedAndStackless() {
        assertThat(OrderBook.PRICE_LEVEL_POOL_FULL)
                .hasMessage("Rejection from order book: Price Level Pool is Full!");
        assertThat(OrderBook.PRICE_LEVEL_POOL_FULL.getStackTrace()).isEmpty();

        assertThat(OrderBook.BID_PRICE_ARRAY_FULL)
                .hasMessage("Rejection from order book: Bid Price Array is Full!");
        assertThat(OrderBook.BID_PRICE_ARRAY_FULL.getStackTrace()).isEmpty();

        assertThat(OrderBook.ASK_PRICE_ARRAY_FULL)
                .hasMessage("Rejection from order book: Ask Price Array is Full!");
        assertThat(OrderBook.ASK_PRICE_ARRAY_FULL.getStackTrace()).isEmpty();
    }
}
