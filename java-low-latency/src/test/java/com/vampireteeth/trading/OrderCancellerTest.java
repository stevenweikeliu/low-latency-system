package com.vampireteeth.trading;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;

class OrderCancellerTest {

    private final OrderCanceller canceller = new OrderCanceller();
    private ZeroAllocationOrderBook book;

    @BeforeEach
    void setUp() {
        book = new ZeroAllocationOrderBook(ticks(195.00));
    }

    private static OrderEvent cancelOrder(long orderId) {
        OrderEvent event = new OrderEvent();
        event.reset();
        event.orderId = orderId;
        event.action = OrderAction.CANCEL;
        return event;
    }

    @Test
    void cancelRemovesARestingOrderAndEmitsCancelled() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent cancel = cancelOrder(1);

        canceller.cancel(book, cancel);

        assertThat(cancel.resultCount()).isEqualTo(1);
        assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(cancel.failureReason(0)).isZero();
        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void cancelRemovesAnInteriorOrderPreservingFifo() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        book.insertNewOrder(2, 200, 2_000_200, 100, 2, Side.SELL);
        book.insertNewOrder(3, 300, 2_000_200, 100, 3, Side.SELL);

        OrderEvent cancel = cancelOrder(2);
        canceller.cancel(book, cancel);

        assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(book.findOrder(2)).isEqualTo(-1);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(200);

        book.updateBestAsk(0); // removes head order 1
        assertThat(book.bestAskOrderId()).isEqualTo(3);
    }

    @Test
    void cancelRejectsAnUnknownOrder() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent cancel = cancelOrder(99);

        canceller.cancel(book, cancel);

        assertThat(cancel.resultCount()).isEqualTo(1);
        assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
        assertThat(cancel.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
        assertThat(book.findOrder(1)).isNotEqualTo(-1);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
    }

    @Test
    void cancelIgnoresOrderTypeAndCancelsByOrderId() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent cancel = cancelOrder(1);
        cancel.orderType = OrderType.MARKET;

        canceller.cancel(book, cancel);

        assertThat(cancel.resultCount()).isEqualTo(1);
        assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }
}
