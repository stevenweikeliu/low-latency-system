package com.vampireteeth.trading;

public interface OrderBook {
    long bestBid();

    long bestAsk();

    void insertNewOrder(long orderId, long clientId, long price, long remaining, long seq, int side);

    void insert(Order order);

    Order pollFromBids();

    Order pollFromAsks();
}
