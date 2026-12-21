package com.vampireteeth.trading;

/**
 * Applies one order event to a single order book on the matching thread.
 * Stateless and allocation-free; callers resolve the book by symbol.
 */
final class OrderMatcher {

    void match(OrderBook book, OrderEvent event) {
        switch (event.action()) {
            case OrderAction.NEW:
                handleNew(book, event);
                break;
            case OrderAction.CANCEL:
                handleCancel(book, event);
                break;
            case OrderAction.MODIFY:
                handleModify(book, event);
                break;
        }
    }

    private void handleCancel(OrderBook book, OrderEvent event) {
        if (book.cancelOrder(event.orderId())) {
            event.setCancelled();
            event.incResultCount();
        } else {
            reject(event, OrderEvent.RejectionReason.ORDER_NOT_FOUND);
        }
    }

    private void handleModify(OrderBook book, OrderEvent event) {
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
        if (!book.cancelOrder(orderId)) {
            reject(event, OrderEvent.RejectionReason.ORDER_NOT_FOUND);
            return;
        }
        event.setCancelled();
        event.incResultCount();
        matchAgainstBook(book, event, quantity);
    }

    private void reject(OrderEvent event, byte reason) {
        event.setRejectedResult(reason);
        event.incResultCount();
    }

    private void handleNew(OrderBook book, OrderEvent event) {
        long price = event.priceTicks();
        int side = event.side();

        if (!book.priceRangeCheck(price, side)) {
            event.setPriceRejectedResult();
            event.incResultCount();
            return;
        }
        matchAgainstBook(book, event, event.quantity());
    }

    private void matchAgainstBook(OrderBook book, OrderEvent event, long remaining) {
        if (event.side() == Side.BUY) {
            // BUY: walk the ASK side
            handleBuy(book, remaining, event.priceTicks(), event.clientId(), event.orderId(), event);
        } else {
            // SELL: walk the BID side
            handleSell(book, remaining, event.priceTicks(), event.clientId(), event.orderId(), event);
        }
    }

    private void handleBuy(OrderBook book, long remaining, long price, long clientId, long orderId, OrderEvent event) {
        PriceLevel bestAsk = book.bestAskLevel();
        boolean selfTradeCancelled = false;

        while (remaining > 0 && bestAsk != null && bestAsk.getPriceTicks() <= price) {
            long bestAskClientId = bestAsk.peekHeadClientId();
            if (bestAskClientId < 0) break;

            // Self-trade check
            if (bestAskClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
                selfTradeCancelled = true;
                break;
            }

            long bestAskQuantity = bestAsk.peekHeadQuantity();
            long bestAskOrderId = bestAsk.peekHeadOrderId();
            long bestAskPriceTicks = bestAsk.getPriceTicks();
            long fillQty = Math.min(remaining, bestAskQuantity);
            remaining -= fillQty;
            var balanceQty = bestAskQuantity - fillQty;
            book.updateBestAsk(balanceQty);
            event.setExecutionResult(bestAskPriceTicks, fillQty, bestAskOrderId, bestAskClientId);
            event.incResultCount();
            if (balanceQty == 0) {
                bestAsk = book.bestAskLevel();
            }
        }
        // Residual rests on the bid side
        if (remaining > 0 && !selfTradeCancelled) {
            try {
                book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), Side.BUY);
                event.setNewOrderResult();
                event.incResultCount();
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
            }
        }
    }

    private void handleSell(OrderBook book, long remaining, long price, long clientId, long orderId, OrderEvent event) {
        PriceLevel bestBid = book.bestBidLevel();
        boolean selfTradeCancelled = false;

        while (remaining > 0 && bestBid != null && bestBid.getPriceTicks() >= price) {
            long bestBidClientId = bestBid.peekHeadClientId();
            if (bestBidClientId < 0) break;

            if (bestBidClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
                selfTradeCancelled = true;
                break;
            }

            long bestBidQuantity = bestBid.peekHeadQuantity();
            long bestBidOrderId = bestBid.peekHeadOrderId();
            long bestBidPriceTicks = bestBid.getPriceTicks();
            long fillQty = Math.min(remaining, bestBidQuantity);
            remaining -= fillQty;
            var balanceQty = bestBidQuantity - fillQty;
            book.updateBestBid(balanceQty);
            event.setExecutionResult(bestBidPriceTicks, fillQty, bestBidOrderId, bestBidClientId);
            event.incResultCount();
            if (balanceQty == 0) {
                bestBid = book.bestBidLevel();
            }
        }
        if (remaining > 0 && !selfTradeCancelled) {
            try {
                book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), Side.SELL);
                event.setNewOrderResult();
                event.incResultCount();
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
            }
        }
    }
}
