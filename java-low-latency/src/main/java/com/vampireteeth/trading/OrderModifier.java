package com.vampireteeth.trading;

final class OrderModifier {

    private final OrderMatcher matcher;

    OrderModifier(OrderMatcher matcher) {
        this.matcher = matcher;
    }

    void modify(OrderBook book, OrderEvent event) {
        long orderId = event.orderId();
        long location = book.findOrder(orderId);
        if (location < 0) {
            reject(event, OrderEvent.RejectionReason.ORDER_NOT_FOUND);
            return;
        }
        long quantity = event.quantity();
        if (quantity <= 0) {
            reject(event, OrderEvent.RejectionReason.INVALID_QUANTITY);
            return;
        }
        long price = event.priceTicks();
        int side = event.side();
        if (!book.priceRangeCheck(price, side)) {
            reject(event, OrderEvent.RejectionReason.PRICE_OUT_OF_RANGE);
            return;
        }

        long existingPrice = book.orderPrice(location);
        int existingSide = book.orderSide(location);
        if (existingPrice == price && existingSide == side) {
            long existingQuantity = book.orderQuantity(location);
            if (quantity == existingQuantity) {
                reject(event, OrderEvent.RejectionReason.INVALID_QUANTITY);
                return;
            }
            if (quantity < existingQuantity) {
                book.updateOrderQuantity(location, quantity);
                event.setModifiedResult(quantity);
                event.incResultCount();
                return;
            }
            // Higher quantity at the same price gives up time priority without matching.
            book.updateOrderQuantity(location, quantity);
            book.moveOrderToTail(location);
            event.setCancelled();
            event.incResultCount();
            event.setNewOrderResult();
            event.incResultCount();
            return;
        }

        // Price or side changed: remove the old order and process the replacement as new.
        if (!book.cancelOrderAt(orderId, location)) {
            reject(event, OrderEvent.RejectionReason.ORDER_NOT_FOUND);
            return;
        }
        event.setCancelled();
        event.incResultCount();
        matcher.matchReplacement(book, event, quantity);
    }

    private void reject(OrderEvent event, byte reason) {
        event.setRejectedResult(reason);
        event.incResultCount();
    }
}
