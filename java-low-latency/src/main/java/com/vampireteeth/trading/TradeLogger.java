package com.vampireteeth.trading;

public interface TradeLogger {
    boolean logExecution(long timestamp, long orderId, long price, long quantity);

    boolean logSelfTradeRejected(long timestamp, long incomingOrderId, long restingOrderId, long clientId);

    boolean logOrderCancelled(long timestamp, long orderId, long reasonCode);

    boolean logOrderNew(long timestamp, long orderId, long price, long quantity);

    int drainLogs();

    long getDroppedLogCount();
}
