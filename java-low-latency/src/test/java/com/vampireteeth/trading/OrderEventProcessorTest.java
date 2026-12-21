package com.vampireteeth.trading;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.vampireteeth.trading.OrderBook.ticks;
import static org.assertj.core.api.Assertions.assertThat;

class OrderEventProcessorTest {

    private final OrderEventProcessor processor = new OrderEventProcessor();
    private ZeroAllocationOrderBook book;

    @BeforeEach
    void setUp() {
        book = new ZeroAllocationOrderBook(ticks(195.00));
    }

    private static OrderEvent order(long orderId, long price, long quantity, int side, int action) {
        OrderEvent event = new OrderEvent();
        event.reset();
        event.orderId = orderId;
        event.clientId = 100;
        event.symbolId = 0;
        event.priceTicks = price;
        event.quantity = quantity;
        event.side = side;
        event.action = action;
        event.seq = orderId;
        return event;
    }

    @Test
    void dispatchesNewOrdersToTheMatcher() {
        OrderEvent event = order(1, 2_000_200, 100, Side.SELL, OrderAction.NEW);

        processor.process(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
    }

    @Test
    void dispatchesCancelOrdersToTheCanceller() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent event = order(1, 2_000_200, 100, Side.SELL, OrderAction.CANCEL);

        processor.process(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void dispatchesModifyOrdersToTheModifier() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent event = order(1, 2_000_200, 40, Side.SELL, OrderAction.MODIFY);

        processor.process(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_MODIFIED);
        assertThat(event.remainingQty()).isEqualTo(40);
        assertThat(book.orderQuantity(book.findOrder(1))).isEqualTo(40);
    }

    @Test
    void ignoresUnknownActionsWithoutChangingTheBookOrEvent() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent event = order(2, 2_000_200, 100, Side.SELL, 99);

        processor.process(book, event);

        assertThat(event.resultCount()).isZero();
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.findOrder(1)).isNotEqualTo(-1);
    }
}
