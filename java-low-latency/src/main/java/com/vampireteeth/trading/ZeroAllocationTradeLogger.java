package com.vampireteeth.trading;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.ManyToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;

import java.nio.ByteBuffer;

/**
 * Multi-event zero-allocation binary logger using Agrona RingBuffer.
 * Supports Order Executions, Self-Trade Rejections, and Order Cancellations.
 */
public class ZeroAllocationTradeLogger implements TradeLogger {

    private static final int BUFFER_CAPACITY = 1024 * 1024 + RingBufferDescriptor.TRAILER_LENGTH;
    private final UnsafeBuffer offHeapBuffer;
    private final ManyToOneRingBuffer ringBuffer;

    // Reusable thread-local encoding buffer (128 bytes scratch space)
    private final ThreadLocal<UnsafeBuffer> scratchBuffer =
            ThreadLocal.withInitial(() -> new UnsafeBuffer(ByteBuffer.allocateDirect(128)));

    // --- Message Type Identifiers ---
    public static final int MSG_TYPE_ORDER_EXECUTED    = 1;
    public static final int MSG_TYPE_SELF_TRADE_REJECT  = 2;
    public static final int MSG_TYPE_ORDER_CANCELLED    = 3;
    public static final int MSG_TYPE_ORDER_NEW    = 4;

    // --- Offset Definitions per Message Type ---

    // Type 1: Order Executed (32 bytes)
    private static final int EXEC_OFFSET_TIMESTAMP = 0;   // long (8 bytes)
    private static final int EXEC_OFFSET_ORDER_ID  = 8;   // long (8 bytes)
    private static final int EXEC_OFFSET_PRICE     = 16;  // long (8 bytes)
    private static final int EXEC_OFFSET_QUANTITY  = 24;  // long  (8 bytes)
    private static final int EXEC_MSG_LEN          = 32;

    // Type 2: Self-Trade Rejected (32 bytes)
    private static final int STR_OFFSET_TIMESTAMP  = 0;   // long (8 bytes)
    private static final int STR_OFFSET_INCOMING_ID = 8;   // long (8 bytes)
    private static final int STR_OFFSET_RESTING_ID  = 16;  // long (8 bytes)
    private static final int STR_OFFSET_CLIENT_ID   = 24;  // long  (8 bytes)
    private static final int STR_MSG_LEN           = 32;

    // Type 3: Order Cancelled (24 bytes)
    private static final int CANCEL_OFFSET_TIMESTAMP = 0;  // long (8 bytes)
    private static final int CANCEL_OFFSET_ORDER_ID  = 8;  // long (8 bytes)
    private static final int CANCEL_OFFSET_REASON    = 16; // long (8 bytes)
    private static final int CANCEL_MSG_LEN          = 24;

    // Type 4: New Order (32 bytes)
    private static final int NEW_OFFSET_TIMESTAMP = 0; // long (8 bytes)
    private static final int NEW_OFFSET_ORDER_ID = 8; // long (8 bytes)
    private static final int NEW_OFFSET_PRICE     = 16;  // long (8 bytes)
    private static final int NEW_OFFSET_QUANTITY  = 24;  // long  (8 bytes)
    private static final int NEW_MSG_LEN          = 32;

    private volatile long droppedLogCount = 0;

    public ZeroAllocationTradeLogger() {
        this.offHeapBuffer = new UnsafeBuffer(ByteBuffer.allocateDirect(BUFFER_CAPACITY));
        this.ringBuffer = new ManyToOneRingBuffer(offHeapBuffer);
    }

    // ------------------------------------------------------------------------
    // HOTPATH ENCODER METHODS (Executed on Matching Engine thread - 0.000 B/op)
    // ------------------------------------------------------------------------

    /** Log Order Execution */
    @Override
    public boolean logExecution(long timestamp, long orderId, long price, long quantity) {
        UnsafeBuffer scratch = scratchBuffer.get();
        scratch.putLong(EXEC_OFFSET_TIMESTAMP, timestamp);
        scratch.putLong(EXEC_OFFSET_ORDER_ID, orderId);
        scratch.putLong(EXEC_OFFSET_PRICE, price);
        scratch.putLong(EXEC_OFFSET_QUANTITY, quantity);

        return publish(MSG_TYPE_ORDER_EXECUTED, scratch, EXEC_MSG_LEN);
    }

    /** Log Self-Trade Prevention Rejection */
    @Override
    public boolean logSelfTradeRejected(long timestamp, long incomingOrderId, long restingOrderId, long clientId) {
        UnsafeBuffer scratch = scratchBuffer.get();
        scratch.putLong(STR_OFFSET_TIMESTAMP, timestamp);
        scratch.putLong(STR_OFFSET_INCOMING_ID, incomingOrderId);
        scratch.putLong(STR_OFFSET_RESTING_ID, restingOrderId);
        scratch.putLong(STR_OFFSET_CLIENT_ID, clientId);

        return publish(MSG_TYPE_SELF_TRADE_REJECT, scratch, STR_MSG_LEN);
    }

    /** Log Order Cancellation */
    @Override
    public boolean logOrderCancelled(long timestamp, long orderId, long reasonCode) {
        UnsafeBuffer scratch = scratchBuffer.get();
        scratch.putLong(CANCEL_OFFSET_TIMESTAMP, timestamp);
        scratch.putLong(CANCEL_OFFSET_ORDER_ID, orderId);
        scratch.putLong(CANCEL_OFFSET_REASON, reasonCode);

        return publish(MSG_TYPE_ORDER_CANCELLED, scratch, CANCEL_MSG_LEN);
    }

    @Override
    public boolean logOrderNew(long timestamp, long orderId, long price, long quantity) {
        UnsafeBuffer scratch = scratchBuffer.get();
        scratch.putLong(NEW_OFFSET_TIMESTAMP, timestamp);
        scratch.putLong(NEW_OFFSET_ORDER_ID, orderId);
        scratch.putLong(NEW_OFFSET_PRICE, price);
        scratch.putLong(NEW_OFFSET_QUANTITY, quantity);

        return publish(MSG_TYPE_ORDER_NEW, scratch, NEW_MSG_LEN);
    }

    private boolean publish(int msgTypeId, UnsafeBuffer src, int length) {
        boolean published = ringBuffer.write(msgTypeId, src, 0, length);
        if (!published) {
            droppedLogCount++;
        }
        return published;
    }

    // ------------------------------------------------------------------------
    // CONSUMER DISPATCHER LOOP (Executed on Background Logger thread)
    // ------------------------------------------------------------------------

    @Override
    public int drainLogs() {
        return ringBuffer.read((msgTypeId, buffer, index, length) -> {
            switch (msgTypeId) {
                case MSG_TYPE_ORDER_EXECUTED -> {
                    long ts   = buffer.getLong(index + EXEC_OFFSET_TIMESTAMP);
                    long id   = buffer.getLong(index + EXEC_OFFSET_ORDER_ID);
                    long px   = buffer.getLong(index + EXEC_OFFSET_PRICE);
                    long qty   = buffer.getLong(index + EXEC_OFFSET_QUANTITY);
                    System.out.printf("[%d] EXECUTION orderId=%d price=%d qty=%d%n", ts, id, px, qty);
                }
                case MSG_TYPE_SELF_TRADE_REJECT -> {
                    long ts         = buffer.getLong(index + STR_OFFSET_TIMESTAMP);
                    long incomingId = buffer.getLong(index + STR_OFFSET_INCOMING_ID);
                    long restingId  = buffer.getLong(index + STR_OFFSET_RESTING_ID);
                    long clientId    = buffer.getLong(index + STR_OFFSET_CLIENT_ID);
                    System.out.printf("[%d] STP REJECT incomingId=%d restingId=%d clientId=%d%n",
                            ts, incomingId, restingId, clientId);
                }
                case MSG_TYPE_ORDER_CANCELLED -> {
                    long ts     = buffer.getLong(index + CANCEL_OFFSET_TIMESTAMP);
                    long id     = buffer.getLong(index + CANCEL_OFFSET_ORDER_ID);
                    long reason = buffer.getLong(index + CANCEL_OFFSET_REASON);
                    System.out.printf("[%d] CANCEL orderId=%d reasonCode=%d%n", ts, id, reason);
                }
                case MSG_TYPE_ORDER_NEW -> {
                    long ts   = buffer.getLong(index + NEW_OFFSET_TIMESTAMP);
                    long id   = buffer.getLong(index + NEW_OFFSET_ORDER_ID);
                    long px   = buffer.getLong(index + NEW_OFFSET_PRICE);
                    long qty   = buffer.getLong(index + NEW_OFFSET_QUANTITY);
                    System.out.printf("[%d] NEW orderId=%d price=%d qty=%d%n", ts, id, px, qty);
                }
                default -> System.err.printf("Unknown message type ID: %d%n", msgTypeId);
            }
        });
    }

    @Override
    public long getDroppedLogCount() {
        return droppedLogCount;
    }
}