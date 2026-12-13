package com.vampireteeth.trading;

public interface OrderBook {
    String MSG_PRICE_LEVEL_POOL_FULL = "Rejection from order book: Price Level Pool is Full!";
    String MSG_BID_PRICE_ARRAY_FULL = "Rejection from order book: Bid Price Array is Full!";
    String MSG_ASK_PRICE_ARRAY_FULL = "Rejection from order book: Ask Price Array is Full!";

    IllegalStateException PRICE_LEVEL_POOL_FULL = new IllegalStateException() {
        @Override
        public String getMessage() {
            return MSG_PRICE_LEVEL_POOL_FULL;
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this; // stop allocation introduced by JVM filling the stack trace
        }
    };

    IllegalStateException BID_PRICE_ARRAY_FULL = new IllegalStateException() {
        @Override
        public String getMessage() {
            return MSG_BID_PRICE_ARRAY_FULL;
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this; // stop allocation introduced by JVM filling the stack trace
        }
    };

    IllegalStateException ASK_PRICE_ARRAY_FULL = new IllegalStateException() {
        @Override
        public String getMessage() {
            return MSG_ASK_PRICE_ARRAY_FULL;
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this; // stop allocation introduced by JVM filling the stack trace
        }
    };

    // Price helper: 199.98 → 1_999_800 ticks (4 dp)
    static long ticks(double price) {
        return Math.round(price * 10_000);
    }

    long bestBid();

    long bestAsk();

    void insertNewOrder(long orderId, long clientId, long price, long remaining, long seq, int side);

    long bestAskClientId();

    long bestAskOrderId();

    long bestAskOrderQuantity();

    long bestAskPriceTicks();

    long bestBidClientId();

    long bestBidOrderId();

    long bestBidOrderQuantity();

    long bestBidPriceTicks();

    void updateBestAsk(long quantity);

    void updateBestBid(long quantity);

    boolean priceRangeCheck(long price, int side);
}
