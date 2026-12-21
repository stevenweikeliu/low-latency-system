package com.vampireteeth.trading;

final class OrderEventProcessor {

    private final OrderMatcher matcher = new OrderMatcher();
    private final OrderCanceller canceller = new OrderCanceller();
    private final OrderModifier modifier = new OrderModifier(matcher);

    void process(OrderBook book, OrderEvent event) {
        switch (event.action()) {
            case OrderAction.NEW -> matcher.matchNew(book, event);
            case OrderAction.CANCEL -> canceller.cancel(book, event);
            case OrderAction.MODIFY -> modifier.modify(book, event);
            default -> { /* ignore unknown actions */ }
        }
    }
}
