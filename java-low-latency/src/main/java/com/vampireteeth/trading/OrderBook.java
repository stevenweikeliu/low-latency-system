package com.vampireteeth.trading;

public interface OrderBook {
    String MSG_PRICE_LEVEL_POOL_FULL = "Rejection from order book: Price Level Pool is Full!";
    String MSG_BID_PRICE_ARRAY_FULL = "Rejection from order book: Bid Price Array is Full!";
    String MSG_ASK_PRICE_ARRAY_FULL = "Rejection from order book: Ask Price Array is Full!";

    IllegalStateException PRICE_LEVEL_POOL_FULL =
            StacklessExceptions.illegalState(MSG_PRICE_LEVEL_POOL_FULL);

    IllegalStateException BID_PRICE_ARRAY_FULL =
            StacklessExceptions.illegalState(MSG_BID_PRICE_ARRAY_FULL);

    IllegalStateException ASK_PRICE_ARRAY_FULL =
            StacklessExceptions.illegalState(MSG_ASK_PRICE_ARRAY_FULL);

    // Price helper: 199.98 → 1_999_800 ticks (4 dp)
    static long ticks(double price) {
        return Math.round(price * 10_000);
    }

    long bestBid();

    long bestAsk();

    PriceLevel bestBidLevel();

    PriceLevel bestAskLevel();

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
