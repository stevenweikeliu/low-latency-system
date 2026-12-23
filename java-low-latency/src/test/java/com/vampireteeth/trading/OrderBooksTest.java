package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OrderBooksTest {

    private final List<Long> requestedMinTicks = new ArrayList<>();
    private final OrderBooks books = new OrderBooks(minPriceTick -> {
        requestedMinTicks.add(minPriceTick);
        return new StubBook();
    });

    @Test
    void createsABookWithTheRequestedMinPriceTick() {
        OrderBook book = books.setUp(1, 1_950_000L);

        assertThat(book).isNotNull();
        assertThat(books.get(1)).isSameAs(book);
        assertThat(requestedMinTicks).containsExactly(1_950_000L);
    }

    @Test
    void setUpIsIdempotentForTheSameSymbol() {
        OrderBook first = books.setUp(1, 1_950_000L);

        OrderBook second = books.setUp(1, 2_000_000L);

        assertThat(second).isSameAs(first);
        assertThat(requestedMinTicks).containsExactly(1_950_000L);
    }

    @Test
    void differentSymbolsGetDifferentBooks() {
        OrderBook one = books.setUp(1, 1_950_000L);
        OrderBook two = books.setUp(2, 2_000_000L);

        assertThat(two).isNotSameAs(one);
        assertThat(books.get(1)).isSameAs(one);
        assertThat(books.get(2)).isSameAs(two);
        assertThat(requestedMinTicks).containsExactly(1_950_000L, 2_000_000L);
    }

    @Test
    void getReturnsNullForAnUnknownSymbol() {
        assertThat(books.get(42)).isNull();
    }

    private static final class StubBook implements OrderBook {
        @Override
        public long bestBid() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestAsk() {
            throw new UnsupportedOperationException();
        }

        @Override
        public PriceLevel bestBidLevel() {
            throw new UnsupportedOperationException();
        }

        @Override
        public PriceLevel bestAskLevel() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean insertNewOrder(long orderId, long clientId, long price, long remaining, long seq, int side) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestAskClientId() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestAskOrderId() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestAskOrderQuantity() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestAskPriceTicks() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestBidClientId() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestBidOrderId() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestBidOrderQuantity() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long bestBidPriceTicks() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void updateBestAsk(long quantity) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void updateBestBid(long quantity) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean priceRangeCheck(long price, int side) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long findOrder(long orderId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long orderPrice(long location) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int orderSide(long location) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long orderQuantity(long location) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void updateOrderQuantity(long location, long newQuantity) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void moveOrderToTail(long location) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean cancelOrder(long orderId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean cancelOrderAt(long orderId, long location) {
            throw new UnsupportedOperationException();
        }
    }
}
