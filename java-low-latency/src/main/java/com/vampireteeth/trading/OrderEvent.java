package com.vampireteeth.trading;

public class OrderEvent {

    static class ResultType {
        static final int RESULT_SELF_TRADE_REJECTED = 0xFFFFFFFF;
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
    int resultType = -1;
    long restingOrderId;
    long restingOrderClientId;
    long filledQty;

    long remainingQty;
    long executedPriceTicks;
    byte failureReason;

    public void reset() {
        orderId = 0;
        clientId = 0;
        symbolId = 0;
        priceTicks = 0;
        quantity = 0;
        side = 0;
        action = 0;
        seq = 0;

        resultType = -1;
        restingOrderId = 0;
        restingOrderClientId = 0;
        filledQty = 0;
        remainingQty = 0;
        executedPriceTicks = 0;
        failureReason = 0;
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

    public byte failureReason() {
        return failureReason;
    }

    public long executedPriceTicks() {
        return executedPriceTicks;
    }

    public long filledQty() {
        return filledQty;
    }

    public long restingOrderId() {
        return restingOrderId;
    }

    public int resultType() {
        return resultType;
    }

    public long sellOrderId() {
        return side == 0 /*is buy*/ ? restingOrderId : orderId;
    }

    public long buyOrderId() {
        return side == 0 /*is buy*/ ? orderId : restingOrderId;
    }

    public long remainingQty() {
        return remainingQty;
    }

    public long restingOrderClientId() {
        return restingOrderClientId;
    }

    // State update functions: called in hot-path
    public void setSelfTradeRejectedResult() {
        this.resultType = ResultType.RESULT_SELF_TRADE_REJECTED;
    }

    public void setPriceRejectedResult() {
        this.resultType = ResultType.RESULT_PRICE_REJECTED;
    }

    public void setNewOrderResult() {
        this.resultType = ResultType.RESULT_NEW_ORDER;
    }

    public boolean isExecuted() {
        return resultType == ResultType.RESULT_FULLY_EXECUTED ||
                resultType == ResultType.RESULT_PARTIAL_EXECUTED;
    }

    public void setExecutionResult(long executedPriceTicks, long filledQty, long restingOrderId, long restingClientId) {
        this.executedPriceTicks = executedPriceTicks;
        this.restingOrderId = restingOrderId;
        this.restingOrderClientId = restingClientId;

        if (filledQty > quantity) {
            filledQty = quantity;
        }
        if (filledQty == quantity) {
            this.resultType = ResultType.RESULT_FULLY_EXECUTED;
            this.filledQty = filledQty;
            this.remainingQty = 0;
        } else {
            this.resultType = ResultType.RESULT_PARTIAL_EXECUTED;
            this.filledQty = filledQty;
            this.remainingQty = quantity - filledQty;
        }
    }

    public void setCancelled() {
        this.resultType = ResultType.RESULT_CANCELLED;
    }

}
