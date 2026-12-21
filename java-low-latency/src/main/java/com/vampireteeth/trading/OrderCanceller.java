package com.vampireteeth.trading;

final class OrderCanceller {

    void cancel(OrderBook book, OrderEvent event) {
        if (book.cancelOrder(event.orderId())) {
            event.setCancelled();
            event.incResultCount();
        } else {
            event.setRejectedResult(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
            event.incResultCount();
        }
    }
}
