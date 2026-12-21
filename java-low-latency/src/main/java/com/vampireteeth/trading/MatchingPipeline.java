package com.vampireteeth.trading;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;

import java.util.concurrent.ThreadFactory;

/**
 * Owns the ingress ring and its Disruptor handler graph: the matching stage runs first, then
 * the trade logging handler and the user handler run in parallel. Also owns starting and
 * stopping the trade logger around the pipeline lifecycle.
 */
final class MatchingPipeline {

    private final Disruptor<OrderEvent> orderDisruptor;
    private final RingBuffer<OrderEvent> orderRing;
    private final TradeLogger logger;

    MatchingPipeline(int orderBufferSize,
                     ThreadFactory threadFactory,
                     EventHandler<OrderEvent> matchingHandler,
                     TradeLogger logger,
                     EventHandler<OrderEvent> orderEventHandler) {
        this.logger = logger;
        this.orderDisruptor = new Disruptor<>(
                OrderEvent::new,
                orderBufferSize,
                threadFactory,
                ProducerType.SINGLE,
                new BusySpinWaitStrategy()
        );
        if (orderEventHandler == null) {
            this.orderDisruptor
                    .handleEventsWith(matchingHandler)
                    .then(new TradeLoggingHandler(logger));
        } else {
            this.orderDisruptor
                    .handleEventsWith(matchingHandler)
                    .then(new TradeLoggingHandler(logger), orderEventHandler);
        }
        this.orderRing = orderDisruptor.getRingBuffer();
    }

    RingBuffer<OrderEvent> ringBuffer() {
        return orderRing;
    }

    void start() {
        logger.start();
        orderDisruptor.start();
    }

    void shutDown() {
        orderDisruptor.shutdown();
        logger.shutDown();
    }
}
