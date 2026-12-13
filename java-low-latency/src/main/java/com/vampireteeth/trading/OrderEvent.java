package com.vampireteeth.trading;

public class OrderEvent {

    static class ResultType {
        static final int RESULT_SELF_TRADE_CANCELED = 0xFFFFFFFF;
        static final int RESULT_FULLY_EXECUTED = 0;
        static final int RESULT_PARTIAL_EXECUTED = 1;
        static final int RESULT_NEW_ORDER = 2; // new order with no crossing
        static final int RESULT_PRICE_REJECTED = 3; // price tick is not in the range
        static final int RESULT_CANCELLED = 4;
    }

    long orderId;
    long clientId;
    int symbolId;
    long priceTicks;   // fixed-point: price * 10_000 (4 decimal places)
    long quantity;
    int side;          // 0 = BUY, 1 = SELL
    int action;        // 0 = NEW, 1 = CANCEL, 2 = REPLACE
    long seq;          // arrival sequence (time-priority tiebreaker)

    // matching result data
    private static final int MAX_RESULT_COUNT = 16;
    int resultCount = 0;
    int[] resultType = new int[MAX_RESULT_COUNT];
    long[] restingOrderId = new long[MAX_RESULT_COUNT];
    long[] restingOrderClientId = new long[MAX_RESULT_COUNT];
    long[] filledQty = new long[MAX_RESULT_COUNT];
    long[] executedPriceTicks = new long[MAX_RESULT_COUNT];
    byte[] failureReason = new byte[MAX_RESULT_COUNT];

    long remainingQty;

    public void reset() {
        orderId = 0;
        clientId = 0;
        symbolId = 0;
        priceTicks = 0;
        quantity = 0;
        side = 0;
        action = 0;
        seq = 0;

        resultCount = 0;
        remainingQty = 0;
    }

    // Getters
    public long orderId() {
        return orderId;
    }

    public long clientId() {
        return clientId;
    }

    public int symbolId() {
        return symbolId;
    }

    public long priceTicks() {
        return priceTicks;
    }

    public long quantity() {
        return quantity;
    }

    public int side() {
        return side;
    }

    public int action() {
        return action;
    }

    public long seq() {
        return seq;
    }

    public int resultCount() {
        return resultCount;
    }

    public byte[] failureReason() {
        return failureReason;
    }

    public long[] executedPriceTicks() {
        return executedPriceTicks;
    }

    public long[] filledQty() {
        return filledQty;
    }

    public long[] restingOrderId() {
        return restingOrderId;
    }

    public int[] resultType() {
        return resultType;
    }

    public long sellOrderId(int i) {
        if (resultCount == 0 || i >= resultCount) return 0;
        return side == 0 /*is buy*/ ? restingOrderId[i] : orderId;
    }

    public long buyOrderId(int i) {
        if (resultCount == 0 || i >= resultCount) return 0;
        return side == 0 /*is buy*/ ? orderId : restingOrderId[i];
    }

    public long remainingQty() {
        return remainingQty;
    }

    public long[] restingOrderClientId() {
        return restingOrderClientId;
    }

    // State update functions: called in hot-path
    public void setSelfTradeRejectedResult() {
        var idx = resultCount;
        this.resultType[idx] = ResultType.RESULT_SELF_TRADE_CANCELED;
    }

    public void setPriceRejectedResult() {
        var idx = resultCount;
        this.resultType[idx] = ResultType.RESULT_PRICE_REJECTED;
    }

    public void setNewOrderResult() {
        var idx = resultCount;
        this.resultType[idx] = ResultType.RESULT_NEW_ORDER;
    }

    public void setExecutionResult(long executedPriceTicks, long filledQty, long restingOrderId, long restingClientId) {
        int idx = resultCount;
        this.executedPriceTicks[idx] = executedPriceTicks;
        this.restingOrderId[idx] = restingOrderId;
        this.restingOrderClientId[idx] = restingClientId;

        if (filledQty > quantity) {
            filledQty = quantity;
        }
        if (filledQty == quantity) {
            this.resultType[idx] = ResultType.RESULT_FULLY_EXECUTED;
            this.filledQty[idx] = filledQty;
            this.remainingQty = 0;
        } else {
            this.resultType[idx] = ResultType.RESULT_PARTIAL_EXECUTED;
            this.filledQty[idx] = filledQty;
            this.remainingQty = quantity - filledQty;
        }
    }

    public void setCancelled() {
        var idx = resultCount;
        this.resultType[idx] = ResultType.RESULT_CANCELLED;
    }

    public void incResultCount() {
        if (resultCount >= MAX_RESULT_COUNT) {
            return;
        }
        resultCount++;
    }

    public boolean isCancelled() {
        if (resultCount == 0) {
            return false;
        }
        var last = resultCount-1;
        return switch (resultType[last]) {
            case ResultType.RESULT_CANCELLED, ResultType.RESULT_SELF_TRADE_CANCELED -> true;
            default -> false;
        };
    }

}
