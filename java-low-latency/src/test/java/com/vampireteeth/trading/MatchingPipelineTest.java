package com.vampireteeth.trading;

import com.lmax.disruptor.RingBuffer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MatchingPipelineTest {

    private static final ThreadFactory DAEMON_THREADS = runnable -> {
        Thread thread = new Thread(runnable, "test-pipeline");
        thread.setDaemon(true);
        return thread;
    };

    @Test
    void runsMatchingBeforeDownstreamHandlersAndForwardsResultsToTheLogger() throws Exception {
        List<String> downstream = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(2);
        RecordingLogger logger = new RecordingLogger(done);
        MatchingPipeline pipeline = new MatchingPipeline(
                16,
                DAEMON_THREADS,
                (event, seq, endOfBatch) -> {
                    downstream.add("match:" + event.orderId());
                    event.setNewOrderResult();
                    event.incResultCount();
                },
                logger,
                (event, seq, endOfBatch) -> {
                    downstream.add("user:" + event.orderId());
                    done.countDown();
                });
        pipeline.start();
        try {
            RingBuffer<OrderEvent> ring = pipeline.ringBuffer();
            long seq = ring.next();
            try {
                OrderEvent event = ring.get(seq);
                event.reset();
                event.orderId = 1L;
                event.priceTicks = 2_000_200L;
            } finally {
                ring.publish(seq);
            }

            assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(downstream).containsExactly("match:1", "user:1");
            assertThat(logger.newOrders).containsExactly(
                    "seq=" + seq + " orderId=1 price=2000200 qty=0");
        } finally {
            pipeline.shutDown();
        }
    }

    @Test
    void runsMatchingAndLoggingWhenNoUserHandlerIsProvided() throws Exception {
        CountDownLatch logged = new CountDownLatch(1);
        RecordingLogger logger = new RecordingLogger(logged);
        MatchingPipeline pipeline = new MatchingPipeline(
                16,
                DAEMON_THREADS,
                (event, seq, endOfBatch) -> {
                    event.setNewOrderResult();
                    event.incResultCount();
                },
                logger,
                null);
        pipeline.start();
        try {
            RingBuffer<OrderEvent> ring = pipeline.ringBuffer();
            long seq = ring.next();
            try {
                OrderEvent event = ring.get(seq);
                event.reset();
                event.orderId = 1L;
                event.priceTicks = 2_000_200L;
            } finally {
                ring.publish(seq);
            }

            assertThat(logged.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(logger.newOrders).containsExactly(
                    "seq=" + seq + " orderId=1 price=2000200 qty=0");
        } finally {
            pipeline.shutDown();
        }
    }

    @Test
    void startsAndStopsTheLoggerWithThePipeline() {
        RecordingLogger logger = new RecordingLogger(null);
        MatchingPipeline pipeline = new MatchingPipeline(
                16, DAEMON_THREADS, (event, seq, endOfBatch) -> { }, logger, (event, seq, endOfBatch) -> { });

        pipeline.start();
        assertThat(logger.started).isTrue();

        pipeline.shutDown();
        assertThat(logger.stopped).isTrue();
    }

    private static final class RecordingLogger implements TradeLogger {
        private final List<String> newOrders = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch newOrderLogged;
        private volatile boolean started;
        private volatile boolean stopped;

        private RecordingLogger(CountDownLatch newOrderLogged) {
            this.newOrderLogged = newOrderLogged;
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
            newOrders.add("seq=" + seq + " orderId=" + orderId + " price=" + price + " qty=" + quantity);
            if (newOrderLogged != null) {
                newOrderLogged.countDown();
            }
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
            started = true;
        }

        @Override
        public void shutDown() {
            stopped = true;
        }
    }
}
