package com.vampireteeth.trading;

import org.agrona.BufferUtil;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;

import java.lang.foreign.MemorySegment;
import java.nio.file.Path;

/**
 * Multi-event zero-allocation binary logger using Agrona RingBuffer.
 * Supports Order Executions, Self-Trade Rejections, and Order Cancellations.
 */
public class ZeroAllocationTradeLogger implements TradeLogger {

    private static final int BUFFER_CAPACITY = 1024 * 1024 + RingBufferDescriptor.TRAILER_LENGTH;
    private final JournalingMessageHandler journalingMessageHandler;
    private final UnsafeBuffer offHeapBuffer;
    private final OneToOneRingBuffer ringBuffer;
    private final MemorySegment ringBufferSegment;

    // --- Offset Definitions per Message Type ---

    private volatile long droppedLogCount = 0;

    public ZeroAllocationTradeLogger() throws Exception {
        var directBuffer = BufferUtil.allocateDirectAligned(BUFFER_CAPACITY, 64);
        this.offHeapBuffer = new UnsafeBuffer(directBuffer);
        this.ringBufferSegment = MemorySegment.ofBuffer(directBuffer);
        this.ringBuffer = new OneToOneRingBuffer(offHeapBuffer);
        var journaler = new OffHeapEventJournaler(this.ringBufferSegment, Path.of("trading-journal.bin"), (1L<<27) /*128MB*/);
        journalingMessageHandler = new JournalingMessageHandler(journaler);
    }

    // ------------------------------------------------------------------------
    // HOTPATH ENCODER METHODS (Executed on Matching Engine thread - 0.000 B/op)
    // ------------------------------------------------------------------------

    /** Log Order Execution */
    @Override
    public boolean logExecution(long timestamp, long orderId, long price, long quantity) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_EXECUTED, MessageLayout.EXEC_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_TIMESTAMP, timestamp);
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_PRICE, price);
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_QUANTITY, quantity);
        ringBuffer.commit(index);
        return true;
    }

    /** Log Self-Trade Prevention Rejection */
    @Override
    public boolean logSelfTradeRejected(long timestamp, long incomingOrderId, long restingOrderId, long clientId) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_SELF_TRADE_REJECT, MessageLayout.STR_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_TIMESTAMP, timestamp);
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_INCOMING_ID, incomingOrderId);
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_RESTING_ID, restingOrderId);
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_CLIENT_ID, clientId);
        ringBuffer.commit(index);
        return true;
    }

    /** Log Order Cancellation */
    @Override
    public boolean logOrderCancelled(long timestamp, long orderId, long reasonCode) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_CANCELLED, MessageLayout.CANCEL_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index+ MessageLayout.CANCEL_OFFSET_TIMESTAMP, timestamp);
        offHeapBuffer.putLong(index+ MessageLayout.CANCEL_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index+ MessageLayout.CANCEL_OFFSET_REASON, reasonCode);
        ringBuffer.commit(index);
        return true;
    }

    @Override
    public boolean logOrderNew(long timestamp, long orderId, long price, long quantity) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_NEW, MessageLayout.NEW_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_TIMESTAMP, timestamp);
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_PRICE, price);
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_QUANTITY, quantity);
        ringBuffer.commit(index);
        return true;
    }

    // ------------------------------------------------------------------------
    // CONSUMER DISPATCHER LOOP (Executed on Background Logger thread)
    // ------------------------------------------------------------------------
    @Override
    public int drainLogs() {
        return ringBuffer.read(this.journalingMessageHandler, 64);
    }

    @Override
    public long getDroppedLogCount() {
        return droppedLogCount;
    }

    private static class JournalingMessageHandler implements MessageHandler {

        private final OffHeapEventJournaler journaler;

        private JournalingMessageHandler(OffHeapEventJournaler journaler) {
            this.journaler = journaler;
        }

        @Override
        public void onMessage(int msgTypeId, MutableDirectBuffer buffer, int index, int length) {
            var srcSegment = MemorySegment.ofBuffer(buffer.byteBuffer());
            switch (msgTypeId) {
                case MessageLayout.MSG_TYPE_ORDER_EXECUTED -> {
                    journaler.appendMessage(msgTypeId, index, MessageLayout.EXEC_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_SELF_TRADE_REJECT -> {
                    journaler.appendMessage(msgTypeId, 0, MessageLayout.STR_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_ORDER_CANCELLED -> {
                    journaler.appendMessage(msgTypeId, 0, MessageLayout.CANCEL_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_ORDER_NEW -> {
                    journaler.appendMessage(msgTypeId, 0, MessageLayout.NEW_MSG_LEN);
                }
            }
        }
    }
}