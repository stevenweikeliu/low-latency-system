package com.vampireteeth.trading;

import org.agrona.BufferUtil;
import org.agrona.ErrorHandler;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;

import java.lang.foreign.MemorySegment;
import java.util.Objects;
import java.util.concurrent.ThreadFactory;

/**
 * Multi-event zero-allocation binary logger using Agrona RingBuffer.
 * Supports Order Executions, Self-Trade Rejections, and Order Cancellations.
 */
public class ZeroAllocationTradeLogger implements TradeLogger {

    private static class JournalingMessageHandler implements MessageHandler {

        private final MemoryMappedFileJournaler journaler;
        private final MemorySegment ringBufferSegment;

        private JournalingMessageHandler(MemoryMappedFileJournaler journaler, MemorySegment ringBufferSegment) {
            this.journaler = journaler;
            this.ringBufferSegment = ringBufferSegment;
        }

        @Override
        public void onMessage(int msgTypeId, MutableDirectBuffer buffer, int index, int length) {
            switch (msgTypeId) {
                case MessageLayout.MSG_TYPE_ORDER_EXECUTED -> {
                    journaler.appendMessage(msgTypeId, ringBufferSegment, index, MessageLayout.EXEC_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_SELF_TRADE_REJECT -> {
                    journaler.appendMessage(msgTypeId, ringBufferSegment, index, MessageLayout.STR_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_ORDER_CANCELLED -> {
                    journaler.appendMessage(msgTypeId, ringBufferSegment, index, MessageLayout.CANCEL_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_ORDER_NEW -> {
                    journaler.appendMessage(msgTypeId, ringBufferSegment, index, MessageLayout.NEW_MSG_LEN);
                }
                case MessageLayout.MSG_TYPE_ORDER_MODIFIED -> {
                    journaler.appendMessage(msgTypeId, ringBufferSegment, index, MessageLayout.MODIFIED_MSG_LEN);
                }
            }
        }
    }

    static class LogDrainingAgent implements Agent, ErrorHandler {
        private final OneToOneRingBuffer ringBuffer;
        private final JournalingMessageHandler journalingMessageHandler;

        LogDrainingAgent(OneToOneRingBuffer ringBuffer, JournalingMessageHandler journalingMessageHandler) {
            this.ringBuffer = ringBuffer;
            this.journalingMessageHandler = journalingMessageHandler;
        }

        @Override
        public int doWork() throws Exception {
            return ringBuffer.read(this.journalingMessageHandler, 64);
        }

        @Override
        public String roleName() {
            return "trade-logging-drainer";
        }

        @Override
        public void onError(Throwable throwable) {
            // Swallow the error
        }
    }

    private static final int BUFFER_CAPACITY = 1024 * 1024 + RingBufferDescriptor.TRAILER_LENGTH;

    private final MemoryMappedFileJournaler journaler;
    private final JournalingMessageHandler journalingMessageHandler;
    private final AgentRunner logDrainerRunner;

    private final UnsafeBuffer offHeapBuffer;
    private final OneToOneRingBuffer ringBuffer;
    private final MemorySegment ringBufferSegment;
    private final ThreadFactory threadFactory;

    private volatile long droppedLogCount = 0;

    /**
     * @param journaler journaler to write to; the logger takes ownership and closes it on shutdown.
     */
    public ZeroAllocationTradeLogger(ThreadFactory threadFactory, MemoryMappedFileJournaler journaler) {
        this.threadFactory = Objects.requireNonNull(threadFactory, "threadFactory");
        this.journaler = Objects.requireNonNull(journaler, "journaler");

        var directBuffer = BufferUtil.allocateDirectAligned(BUFFER_CAPACITY, 64);
        this.offHeapBuffer = new UnsafeBuffer(directBuffer);
        this.ringBufferSegment = MemorySegment.ofBuffer(directBuffer);
        this.ringBuffer = new OneToOneRingBuffer(offHeapBuffer);
        this.journalingMessageHandler = new JournalingMessageHandler(journaler, ringBufferSegment);
        var logDrainer = new LogDrainingAgent(ringBuffer, journalingMessageHandler);
        var idleStrategy = new BusySpinIdleStrategy();
        logDrainerRunner = new AgentRunner(idleStrategy, logDrainer, null, logDrainer);
    }

    // ------------------------------------------------------------------------
    // HOTPATH ENCODER METHODS (Executed on Matching Engine thread - 0.000 B/op)
    // ------------------------------------------------------------------------

    /** Log Order Execution */
    @Override
    public boolean logExecution(long seq, long orderId, long price, long quantity) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_EXECUTED, MessageLayout.EXEC_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_TIMESTAMP, seq);
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_PRICE, price);
        offHeapBuffer.putLong(index + MessageLayout.EXEC_OFFSET_QUANTITY, quantity);
        ringBuffer.commit(index);
        return true;
    }

    /** Log Self-Trade Prevention Rejection */
    @Override
    public boolean logSelfTradeRejected(long seq, long incomingOrderId, long restingOrderId, long clientId) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_SELF_TRADE_REJECT, MessageLayout.STR_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_TIMESTAMP, seq);
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_INCOMING_ID, incomingOrderId);
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_RESTING_ID, restingOrderId);
        offHeapBuffer.putLong(index+ MessageLayout.STR_OFFSET_CLIENT_ID, clientId);
        ringBuffer.commit(index);
        return true;
    }

    /** Log Order Cancellation */
    @Override
    public boolean logOrderCancelled(long seq, long orderId, long reasonCode) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_CANCELLED, MessageLayout.CANCEL_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index+ MessageLayout.CANCEL_OFFSET_TIMESTAMP, seq);
        offHeapBuffer.putLong(index+ MessageLayout.CANCEL_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index+ MessageLayout.CANCEL_OFFSET_REASON, reasonCode);
        ringBuffer.commit(index);
        return true;
    }

    @Override
    public boolean logOrderNew(long seq, long orderId, long price, long quantity) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_NEW, MessageLayout.NEW_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_TIMESTAMP, seq);
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_PRICE, price);
        offHeapBuffer.putLong(index+ MessageLayout.NEW_OFFSET_QUANTITY, quantity);
        ringBuffer.commit(index);
        return true;
    }

    @Override
    public boolean logOrderModified(long seq, long orderId, long price, long quantity) {
        int index = ringBuffer.tryClaim(MessageLayout.MSG_TYPE_ORDER_MODIFIED, MessageLayout.MODIFIED_MSG_LEN);
        if (index < 0) {
            droppedLogCount++;
            return false;
        }
        offHeapBuffer.putLong(index + MessageLayout.MODIFIED_OFFSET_TIMESTAMP, seq);
        offHeapBuffer.putLong(index + MessageLayout.MODIFIED_OFFSET_ORDER_ID, orderId);
        offHeapBuffer.putLong(index + MessageLayout.MODIFIED_OFFSET_PRICE, price);
        offHeapBuffer.putLong(index + MessageLayout.MODIFIED_OFFSET_QUANTITY, quantity);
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

    @Override
    public void start() {
        AgentRunner.startOnThread(logDrainerRunner, threadFactory);
    }

    @Override
    public void shutDown() {
        // Unblock a drain thread that is spinning for the next journal file before waiting on it.
        journaler.beginClose();
        logDrainerRunner.close();
        try {
            journaler.close();
        } catch (Exception e) {
            // ignore
        }
    }

}