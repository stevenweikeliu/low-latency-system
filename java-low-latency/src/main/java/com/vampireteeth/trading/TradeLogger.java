package com.vampireteeth.trading;

public interface TradeLogger {
    boolean logExecution(long seq, long orderId, long price, long quantity);

    boolean logSelfTradeRejected(long seq, long incomingOrderId, long restingOrderId, long clientId);

    boolean logOrderCancelled(long seq, long orderId, long reasonCode);

    boolean logOrderNew(long seq, long orderId, long price, long quantity);

    boolean logOrderModified(long seq, long orderId, long price, long quantity);

    int drainLogs();

    long getDroppedLogCount();

    void start();

    void shutDown();
}
