package com.vampireteeth.trading;

import com.lmax.disruptor.EventHandler;

/**
 * Translates the result slots of one matched {@link OrderEvent} into {@link TradeLogger} calls.
 * Runs on a downstream Disruptor handler thread, in parallel with the user event handler.
 */
final class TradeLoggingHandler implements EventHandler<OrderEvent> {

    private final TradeLogger logger;

    TradeLoggingHandler(TradeLogger logger) {
        this.logger = logger;
    }

    @Override
    public void onEvent(OrderEvent event, long sequence, boolean endOfBatch) {
        for (int i = 0; i < event.resultCount(); i++) {
            switch (event.resultType(i)) {
                case OrderEvent.ResultType.RESULT_FULLY_EXECUTED -> {
                    logger.logExecution(sequence, event.restingOrderId(i), event.executedPriceTicks(i), event.filledQty(i));
                }
                case OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED -> {
                    logger.logExecution(sequence, event.restingOrderId(i), event.executedPriceTicks(i), event.filledQty(i));
                }
                case OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED ->
                        logger.logSelfTradeRejected(sequence, event.orderId(), event.restingOrderId(i), event.restingOrderClientId(i));
                case OrderEvent.ResultType.RESULT_PRICE_REJECTED, OrderEvent.ResultType.RESULT_CANCELLED -> {
                    logger.logOrderCancelled(sequence, event.orderId(), event.failureReason(i));
                }
                case OrderEvent.ResultType.RESULT_NEW_ORDER -> {
                    logger.logOrderNew(sequence, event.orderId(), event.priceTicks(), event.remainingQty());
                }
                case OrderEvent.ResultType.RESULT_MODIFIED -> {
                    logger.logOrderModified(sequence, event.orderId(), event.priceTicks(), event.remainingQty());
                }
                case OrderEvent.ResultType.RESULT_REJECTED -> {
                    // Rejected operations update only event state and are not journaled.
                }
            }
        }
    }
}
