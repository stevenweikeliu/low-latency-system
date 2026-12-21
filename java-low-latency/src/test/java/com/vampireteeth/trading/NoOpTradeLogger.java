package com.vampireteeth.trading;

/**
 * Allocation-free, I/O-free {@link TradeLogger} for benchmarks that want to isolate the
 * matching path from journal encoding and disk rotation.
 */
final class NoOpTradeLogger implements TradeLogger {

    static final NoOpTradeLogger INSTANCE = new NoOpTradeLogger();

    private NoOpTradeLogger() {
    }

    @Override
    public boolean logExecution(long seq, long orderId, long price, long quantity) {
        return true;
    }

    @Override
    public boolean logSelfTradeRejected(long seq, long incomingOrderId, long restingOrderId, long clientId) {
        return true;
    }

    @Override
    public boolean logOrderCancelled(long seq, long orderId, long reasonCode) {
        return true;
    }

    @Override
    public boolean logOrderNew(long seq, long orderId, long price, long quantity) {
        return true;
    }

    @Override
    public boolean logOrderModified(long seq, long orderId, long price, long quantity) {
        return true;
    }

    @Override
    public int drainLogs() {
        return 0;
    }

    @Override
    public long getDroppedLogCount() {
        return 0;
    }

    @Override
    public void start() {
    }

    @Override
    public void shutDown() {
    }
}
