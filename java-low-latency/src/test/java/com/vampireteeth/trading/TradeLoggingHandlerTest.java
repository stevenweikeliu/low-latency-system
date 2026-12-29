package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TradeLoggingHandlerTest {

    private final List<String> calls = new ArrayList<>();
    private final TradeLoggingHandler handler = new TradeLoggingHandler(new RecordingLogger(calls));

    private static OrderEvent event() {
        OrderEvent event = new OrderEvent();
        event.reset();
        event.orderId = 2001L;
        event.clientId = 3001L;
        event.symbolId = 0;
        event.priceTicks = 2_010_200L;
        event.quantity = 100L;
        event.side = Side.BUY;
        event.action = OrderAction.NEW;
        event.seq = 77L;
        return event;
    }

    @Test
    void logsFullExecutionWithSequenceAndRestingDetails() throws Exception {
        OrderEvent event = event();
        event.setExecutionResult(2_000_200L, 100L, 1001L, 3001L);
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly("execution seq=7 orderId=1001 price=2000200 qty=100");
    }

    @Test
    void logsPartialExecutionWithoutSpuriousResidualNewOrder() throws Exception {
        OrderEvent event = event();
        event.setExecutionResult(2_000_200L, 40L, 1001L, 3001L);
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly(
                "execution seq=7 orderId=1001 price=2000200 qty=40");
    }

    @Test
    void logsModifiedResultWithPriceAndRemainingQuantity() throws Exception {
        OrderEvent event = event();
        event.setModifiedResult(60L);
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly(
                "modified seq=7 orderId=2001 price=2010200 qty=60");
    }

    @Test
    void rejectedResultWritesNoJournalRecord() throws Exception {
        OrderEvent event = event();
        event.setRejectedResult(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).isEmpty();
    }

    @Test
    void logsSelfTradeRejectionWithIncomingAndRestingIds() throws Exception {
        OrderEvent event = event();
        event.setSelfTradeRejectedResult(1001L, 3001L);
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly("selfTrade seq=7 incoming=2001 resting=1001 client=3001");
    }

    @Test
    void logsPriceRejectionAsCancelled() throws Exception {
        OrderEvent event = event();
        event.setPriceRejectedResult();
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly("cancelled seq=7 orderId=2001 reason=0");
    }

    @Test
    void logsCancelledResultAsCancelled() throws Exception {
        OrderEvent event = event();
        event.setCancelled();
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly("cancelled seq=7 orderId=2001 reason=0");
    }

    @Test
    void logsNewOrderWithPriceAndRemainingQuantity() throws Exception {
        OrderEvent event = event();
        event.setExecutionResult(2_000_200L, 40L, 1001L, 3001L);
        event.setNewOrderResult();
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly("new seq=7 orderId=2001 price=2010200 qty=60");
    }

    @Test
    void logsEveryResultSlotInOrder() throws Exception {
        OrderEvent event = event();
        event.quantity = 200L;
        event.setExecutionResult(2_000_000L, 100L, 1001L, 3001L);
        event.incResultCount();
        event.setExecutionResult(2_000_100L, 100L, 1002L, 3002L);
        event.incResultCount();

        handler.onEvent(event, 9L, true);

        assertThat(calls).containsExactly(
                "execution seq=9 orderId=1001 price=2000000 qty=100",
                "execution seq=9 orderId=1002 price=2000100 qty=100");
    }

    @Test
    void logsMarketPartialFillsThenTerminalCancellation() throws Exception {
        OrderEvent event = event();
        event.orderType = OrderType.MARKET;
        event.quantity = 250L;
        event.setExecutionResult(2_000_000L, 60L, 101L, 1001L);
        event.incResultCount();
        event.setExecutionResult(2_000_100L, 40L, 102L, 1002L);
        event.incResultCount();
        event.setCancelledResult(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED, 150L);
        event.incResultCount();

        handler.onEvent(event, 7L, true);

        assertThat(calls).containsExactly(
                "execution seq=7 orderId=101 price=2000000 qty=60",
                "execution seq=7 orderId=102 price=2000100 qty=40",
                "cancelled seq=7 orderId=2001 reason=8");
    }

    private static final class RecordingLogger implements TradeLogger {
        private final List<String> calls;

        private RecordingLogger(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public boolean logExecution(long seq, long orderId, long price, long quantity) {
            calls.add("execution seq=" + seq + " orderId=" + orderId + " price=" + price + " qty=" + quantity);
            return true;
        }

        @Override
        public boolean logSelfTradeRejected(long seq, long incomingOrderId, long restingOrderId, long clientId) {
            calls.add("selfTrade seq=" + seq + " incoming=" + incomingOrderId + " resting=" + restingOrderId
                    + " client=" + clientId);
            return true;
        }

        @Override
        public boolean logOrderCancelled(long seq, long orderId, long reasonCode) {
            calls.add("cancelled seq=" + seq + " orderId=" + orderId + " reason=" + reasonCode);
            return true;
        }

        @Override
        public boolean logOrderNew(long seq, long orderId, long price, long quantity) {
            calls.add("new seq=" + seq + " orderId=" + orderId + " price=" + price + " qty=" + quantity);
            return true;
        }

        @Override
        public boolean logOrderModified(long seq, long orderId, long price, long quantity) {
            calls.add("modified seq=" + seq + " orderId=" + orderId + " price=" + price + " qty=" + quantity);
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
        }

        @Override
        public void shutDown() {
        }
    }
}
