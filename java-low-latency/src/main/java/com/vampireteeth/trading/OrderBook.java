package com.vampireteeth.trading;

public interface OrderBook {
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
}
