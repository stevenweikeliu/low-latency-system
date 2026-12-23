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

/**
 * Matches new and replacement orders against one order book on the matching thread.
 * Stateless and allocation-free; callers resolve the book by symbol.
 */
final class OrderMatcher {

    void matchNew(OrderBook book, OrderEvent event) {
        long price = event.priceTicks();
        int side = event.side();

        if (!book.priceRangeCheck(price, side)) {
            event.setPriceRejectedResult();
            event.incResultCount();
            return;
        }
        if (book.findOrder(event.orderId()) != -1L) {
            event.setRejectedResult(OrderEvent.RejectionReason.DUPLICATE_ORDER_ID);
            event.incResultCount();
            return;
        }
        matchAgainstBook(book, event, event.quantity());
    }

    void matchReplacement(OrderBook book, OrderEvent event, long remaining) {
        matchAgainstBook(book, event, remaining);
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
        long bestAskPriceTicks = bestAsk == null ? 0L : bestAsk.getPriceTicks();
        boolean selfTradeCancelled = false;

        while (remaining > 0 && bestAsk != null && bestAskPriceTicks <= price) {
            if (!event.hasResultCapacity()) break;
            long bestAskClientId = bestAsk.peekHeadClientId();
            if (bestAskClientId < 0) break;

            // Self-trade check
            if (bestAskClientId == clientId) {
                event.setSelfTradeRejectedResult(bestAsk.peekHeadOrderId(), bestAskClientId);
                event.incResultCount();
                selfTradeCancelled = true;
                break;
            }

            long bestAskQuantity = bestAsk.peekHeadQuantity();
            long bestAskOrderId = bestAsk.peekHeadOrderId();
            long fillQty = Math.min(remaining, bestAskQuantity);
            remaining -= fillQty;
            var balanceQty = bestAskQuantity - fillQty;
            book.updateBestAsk(balanceQty);
            event.setExecutionResult(bestAskPriceTicks, fillQty, bestAskOrderId, bestAskClientId);
            event.incResultCount();
            if (balanceQty == 0) {
                bestAsk = book.bestAskLevel();
                if (bestAsk != null) {
                    bestAskPriceTicks = bestAsk.getPriceTicks();
                }
            }
        }
        // Residual rests on the bid side
        if (remaining > 0 && !selfTradeCancelled && event.hasResultCapacity()) {
            restResidual(book, event, orderId, clientId, price, remaining, Side.BUY);
        }
    }

    private void handleSell(OrderBook book, long remaining, long price, long clientId, long orderId, OrderEvent event) {
        PriceLevel bestBid = book.bestBidLevel();
        long bestBidPriceTicks = bestBid == null ? 0L : bestBid.getPriceTicks();
        boolean selfTradeCancelled = false;

        while (remaining > 0 && bestBid != null && bestBidPriceTicks >= price) {
            if (!event.hasResultCapacity()) break;
            long bestBidClientId = bestBid.peekHeadClientId();
            if (bestBidClientId < 0) break;

            if (bestBidClientId == clientId) {
                event.setSelfTradeRejectedResult(bestBid.peekHeadOrderId(), bestBidClientId);
                event.incResultCount();
                selfTradeCancelled = true;
                break;
            }

            long bestBidQuantity = bestBid.peekHeadQuantity();
            long bestBidOrderId = bestBid.peekHeadOrderId();
            long fillQty = Math.min(remaining, bestBidQuantity);
            remaining -= fillQty;
            var balanceQty = bestBidQuantity - fillQty;
            book.updateBestBid(balanceQty);
            event.setExecutionResult(bestBidPriceTicks, fillQty, bestBidOrderId, bestBidClientId);
            event.incResultCount();
            if (balanceQty == 0) {
                bestBid = book.bestBidLevel();
                if (bestBid != null) {
                    bestBidPriceTicks = bestBid.getPriceTicks();
                }
            }
        }
        if (remaining > 0 && !selfTradeCancelled && event.hasResultCapacity()) {
            restResidual(book, event, orderId, clientId, price, remaining, Side.SELL);
        }
    }

    private static void restResidual(OrderBook book, OrderEvent event, long orderId, long clientId,
                                     long price, long remaining, int side) {
        try {
            if (book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), side)) {
                event.setNewOrderResult();
                event.incResultCount();
            } else {
                event.setRejectedResult(OrderEvent.RejectionReason.PRICE_LEVEL_FULL);
                event.incResultCount();
            }
        } catch (RuntimeException e) {
            event.setRejectedResult(OrderEvent.RejectionReason.BOOK_FULL);
            event.incResultCount();
        }
    }
}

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
