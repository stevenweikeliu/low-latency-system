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
        static final int RESULT_MODIFIED = 5;
        static final int RESULT_REJECTED = 6;
    }

    static class RejectionReason {
        static final byte ORDER_NOT_FOUND = 1;
        static final byte INVALID_QUANTITY = 2;
        static final byte PRICE_OUT_OF_RANGE = 3;
        static final byte DUPLICATE_ORDER_ID = 4;
        static final byte PRICE_LEVEL_FULL = 5;
        static final byte BOOK_FULL = 6;
        static final byte UNSUPPORTED_ORDER_TYPE = 7;
        static final byte MARKET_ORDER_UNFILLED = 8;
    }

    long orderId;
    long clientId;
    int symbolId;
    long priceTicks;   // fixed-point: price * 10_000 (4 decimal places)
    long quantity;
    int side;          // Side.BUY or Side.SELL
    int action;        // OrderAction.NEW, CANCEL, or MODIFY
    int orderType;     // OrderType.LIMIT or OrderType.MARKET
    long seq;          // arrival sequence (time-priority tiebreaker)

    private static final int MAX_RESULT_COUNT = 16;
    private int resultCount = 0;
    private boolean remainingInitialized;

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

    // --- Off-heap result slot access (single place for the layout arithmetic) ---
    private static long slotBase(int index) {
        return (long) index << LEN_RES_DATA_SFT;
    }

    private boolean hasResult(int i) {
        return i >= 0 && i < resultCount;
    }

    private byte getByte(int i, int fieldOffset) {
        return this.resultData.get(ValueLayout.JAVA_BYTE, slotBase(i) + fieldOffset);
    }

    private int getInt(int i, int fieldOffset) {
        return this.resultData.get(ValueLayout.JAVA_INT, slotBase(i) + fieldOffset);
    }

    private long getLong(int i, int fieldOffset) {
        return this.resultData.get(ValueLayout.JAVA_LONG, slotBase(i) + fieldOffset);
    }

    private void putByte(int i, int fieldOffset, byte value) {
        this.resultData.set(ValueLayout.JAVA_BYTE, slotBase(i) + fieldOffset, value);
    }

    private void putInt(int i, int fieldOffset, int value) {
        this.resultData.set(ValueLayout.JAVA_INT, slotBase(i) + fieldOffset, value);
    }

    private void putLong(int i, int fieldOffset, long value) {
        this.resultData.set(ValueLayout.JAVA_LONG, slotBase(i) + fieldOffset, value);
    }

    public void reset() {
        orderId = 0;
        clientId = 0;
        symbolId = 0;
        priceTicks = 0;
        quantity = 0;
        side = Side.BUY;
        action = OrderAction.NEW;
        orderType = OrderType.LIMIT;
        seq = 0;

        resultCount = 0;
        remainingQty = 0;
        remainingInitialized = false;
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

    public int orderType() {
        return orderType;
    }

    public long seq() {
        return seq;
    }

    public int resultCount() {
        return resultCount;
    }

    public boolean hasResultCapacity() {
        return hasResultCapacity(0);
    }

    public boolean hasResultCapacity(int reservedSlots) {
        return resultCount < MAX_RESULT_COUNT - reservedSlots;
    }

    public byte failureReason(int i) {
        if (!hasResult(i)) return 0;
        return getByte(i, OFF_FAIL_REASON);
        // return failureReason[i];
    }

    public long executedPriceTicks(int i) {
        if (!hasResult(i)) return 0;
        return getLong(i, OFF_EXEC_PRICE_TICKS);
    }

    public long filledQty(int i) {
        if (!hasResult(i)) return 0;
        return getLong(i, OFF_FILLED_QTY);
    }

    public long restingOrderId(int i) {
        if (!hasResult(i)) return 0;
        return getLong(i, OFF_RESTING_ORDER_ID);
    }

    public int resultType(int i) {
        if (!hasResult(i)) return 0;
        return getInt(i, OFF_RES_TYPE);
    }

    public long sellOrderId(int i) {
        if (!hasResult(i)) return 0;
        var restingOrderId = getLong(i, OFF_RESTING_ORDER_ID);
        return side == Side.BUY ? restingOrderId : orderId;
    }

    public long buyOrderId(int i) {
        if (!hasResult(i)) return 0;
        var restingOrderId = getLong(i, OFF_RESTING_ORDER_ID);
        return side == Side.BUY ? orderId : restingOrderId;
    }

    public long remainingQty() {
        return remainingQty;
    }

    public long restingOrderClientId(int i) {
        if (!hasResult(i)) return 0;
        return getLong(i, OFF_RESTING_ORDER_CLIENT_ID);
    }

    // State update functions: called in hot-path
    public void setSelfTradeRejectedResult(long restingOrderId, long restingClientId) {
        if (resultCount >= MAX_RESULT_COUNT) return;
        putByte(resultCount, OFF_FAIL_REASON, (byte) 0);
        putLong(resultCount, OFF_RESTING_ORDER_ID, restingOrderId);
        putLong(resultCount, OFF_RESTING_ORDER_CLIENT_ID, restingClientId);
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_SELF_TRADE_CANCELED);
    }

    public void setPriceRejectedResult() {
        if (resultCount >= MAX_RESULT_COUNT) return;
        putByte(resultCount, OFF_FAIL_REASON, (byte) 0);
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_PRICE_REJECTED);
    }

    public void setNewOrderResult() {
        if (resultCount >= MAX_RESULT_COUNT) return;
        if (!remainingInitialized) {
            remainingQty = quantity;
            remainingInitialized = true;
        }
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_NEW_ORDER);
    }

    public void setExecutionResult(long executedPriceTicks, long filledQty, long restingOrderId, long restingClientId) {
        if (resultCount >= MAX_RESULT_COUNT) return;
        int idx = resultCount;

        if (!remainingInitialized) {
            remainingQty = quantity;
            remainingInitialized = true;
        }
        if (filledQty > remainingQty) {
            filledQty = remainingQty;
        }
        remainingQty -= filledQty;

        var resType = remainingQty == 0
                ? ResultType.RESULT_FULLY_EXECUTED
                : ResultType.RESULT_PARTIAL_EXECUTED;

        putByte(idx, OFF_FAIL_REASON, (byte) 0);
        putLong(idx, OFF_RESTING_ORDER_ID, restingOrderId);
        putLong(idx, OFF_RESTING_ORDER_CLIENT_ID, restingClientId);
        putLong(idx, OFF_FILLED_QTY, filledQty);
        putLong(idx, OFF_EXEC_PRICE_TICKS, executedPriceTicks);
        putInt(idx, OFF_RES_TYPE, resType);
    }

    public void setCancelled() {
        if (resultCount >= MAX_RESULT_COUNT) return;
        putByte(resultCount, OFF_FAIL_REASON, (byte) 0);
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_CANCELLED);
    }

    public void setCancelledResult(byte reason, long remainingQuantity) {
        if (resultCount >= MAX_RESULT_COUNT) return;
        remainingQty = remainingQuantity;
        remainingInitialized = true;
        putByte(resultCount, OFF_FAIL_REASON, reason);
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_CANCELLED);
    }

    public void setModifiedResult(long remainingQuantity) {
        if (resultCount >= MAX_RESULT_COUNT) return;
        remainingQty = remainingQuantity;
        remainingInitialized = true;
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_MODIFIED);
    }

    public void setRejectedResult(byte reason) {
        if (resultCount >= MAX_RESULT_COUNT) return;
        putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_REJECTED);
        putByte(resultCount, OFF_FAIL_REASON, reason);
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
        return switch (getInt(resultCount - 1, OFF_RES_TYPE)) {
            case ResultType.RESULT_CANCELLED, ResultType.RESULT_SELF_TRADE_CANCELED -> true;
            default -> false;
        };
    }

}
