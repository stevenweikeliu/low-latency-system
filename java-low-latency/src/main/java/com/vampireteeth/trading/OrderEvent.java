package com.vampireteeth.trading;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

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

    private static final int MAX_RESULT_COUNT = 16;
    private int resultCount = 0;

    // matching result data - parallel arrays, slower than single byte array with offsets
    // private int[] resultType = new int[MAX_RESULT_COUNT];
    // private long[] restingOrderId = new long[MAX_RESULT_COUNT];
    // private long[] restingOrderClientId = new long[MAX_RESULT_COUNT];
    // private long[] filledQty = new long[MAX_RESULT_COUNT];
    // private long[] executedPriceTicks = new long[MAX_RESULT_COUNT];
    // private byte[] failureReason = new byte[MAX_RESULT_COUNT];

    // matching result data - single byte array with aligned (64 bytes, with reserved slots) offset
    // Off-heap memory segment with 8 byteAlignment
    private static final int LEN_RES_DATA_SFT = 6;
    private static final int OFF_RES_TYPE = 0; // 4 bytes
    private static final int OFF_FAIL_REASON = 4; // 4 bytes
    private static final int OFF_RESTING_ORDER_ID = 8; // 8 bytes
    private static final int OFF_RESTING_ORDER_CLIENT_ID = 16; // 8 bytes
    private static final int OFF_FILLED_QTY = 24; // 8 bytes
    private static final int OFF_EXEC_PRICE_TICKS = 32; // 8 bytes
    private final MemorySegment resultData = Arena.ofAuto()
                    .allocate((MAX_RESULT_COUNT << LEN_RES_DATA_SFT), 64);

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

    public byte failureReason(int i) {
        if (i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        return (byte)this.resultData.get(ValueLayout.JAVA_BYTE, base+OFF_FAIL_REASON);
        // return failureReason[i];
    }

    public long executedPriceTicks(int i) {
        if (i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        return this.resultData.get(ValueLayout.JAVA_LONG, base+OFF_EXEC_PRICE_TICKS);
    }

    public long filledQty(int i) {
        if (i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        return this.resultData.get(ValueLayout.JAVA_LONG, base+OFF_FILLED_QTY);
    }

    public long restingOrderId(int i) {
        if (i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        return this.resultData.get(ValueLayout.JAVA_LONG, base+OFF_RESTING_ORDER_ID);
    }

    public int resultType(int i) {
        if (i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        return this.resultData.get(ValueLayout.JAVA_INT, base+OFF_RES_TYPE);
    }

    public long sellOrderId(int i) {
        if (resultCount == 0 || i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        var restingOrderId = this.resultData.get(ValueLayout.JAVA_LONG, base+OFF_RESTING_ORDER_ID);
        return side == 0 /*is buy*/ ? restingOrderId : orderId;
    }

    public long buyOrderId(int i) {
        if (resultCount == 0 || i >= resultCount) return 0;
        var base = i << LEN_RES_DATA_SFT;
        var restingOrderId = this.resultData.get(ValueLayout.JAVA_LONG, base+OFF_RESTING_ORDER_ID);
        return side == 0 /*is buy*/ ? orderId : restingOrderId;
    }

    public long remainingQty() {
        return remainingQty;
    }

    public long restingOrderClientId(int i) {
        var base = i << LEN_RES_DATA_SFT;
        return this.resultData.get(ValueLayout.JAVA_LONG, base+OFF_RESTING_ORDER_CLIENT_ID);
    }

    // State update functions: called in hot-path
    public void setSelfTradeRejectedResult() {
        var idx = resultCount;
        var base = idx << LEN_RES_DATA_SFT;
        this.resultData.set(ValueLayout.JAVA_INT, base+OFF_RES_TYPE, ResultType.RESULT_SELF_TRADE_CANCELED);
    }

    public void setPriceRejectedResult() {
        var idx = resultCount;
        var base = idx << LEN_RES_DATA_SFT;
        this.resultData.set(ValueLayout.JAVA_INT, base+OFF_RES_TYPE, ResultType.RESULT_PRICE_REJECTED);
    }

    public void setNewOrderResult() {
        var idx = resultCount;
        var base = idx << LEN_RES_DATA_SFT;
        this.resultData.set(ValueLayout.JAVA_INT, base+OFF_RES_TYPE, ResultType.RESULT_NEW_ORDER);
    }

    public void setExecutionResult(long executedPriceTicks, long filledQty, long restingOrderId, long restingClientId) {
        int idx = resultCount;

        if (filledQty > quantity) {
            filledQty = quantity;
        }

        var isFull = filledQty == quantity;
        var resType = isFull ? ResultType.RESULT_FULLY_EXECUTED : ResultType.RESULT_PARTIAL_EXECUTED;

        var base = idx << LEN_RES_DATA_SFT;
        this.resultData.set(ValueLayout.JAVA_BYTE, base+OFF_FAIL_REASON, (byte)0);
        this.resultData.set(ValueLayout.JAVA_LONG, base+OFF_RESTING_ORDER_ID, restingOrderId);
        this.resultData.set(ValueLayout.JAVA_LONG, base+OFF_RESTING_ORDER_CLIENT_ID, restingClientId);
        this.resultData.set(ValueLayout.JAVA_LONG, base+OFF_FILLED_QTY, filledQty);
        this.resultData.set(ValueLayout.JAVA_LONG, base+OFF_EXEC_PRICE_TICKS, executedPriceTicks);
        this.resultData.set(ValueLayout.JAVA_INT, base+OFF_RES_TYPE, resType);
        this.remainingQty = quantity - filledQty;
    }

    public void setCancelled() {
        var idx = resultCount;
        // this.resultType[idx] = ResultType.RESULT_CANCELLED;
        var base = idx << LEN_RES_DATA_SFT;
        this.resultData.set(ValueLayout.JAVA_INT, base+OFF_RES_TYPE, ResultType.RESULT_CANCELLED);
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
        var last = resultCount - 1;
        // var resType = resultType[last];
        var base = last << LEN_RES_DATA_SFT;
        var resType = this.resultData.get(ValueLayout.JAVA_INT, base+OFF_RES_TYPE);
        return switch (resType) {
            case ResultType.RESULT_CANCELLED, ResultType.RESULT_SELF_TRADE_CANCELED -> true;
            default -> false;
        };
    }

}
