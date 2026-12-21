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
                // TODO: remove from book by orderId
                event.setCancelled();
                event.incResultCount();
                break;
            case OrderAction.MODIFY:
                // TODO: unified modify (cancel + re-insert)
                break;
        }
    }

    private void handleNew(OrderBook book, OrderEvent event) {
        long price = event.priceTicks();
        long remaining = event.quantity();
        long orderId = event.orderId();
        long clientId = event.clientId();
        int side = event.side();

        if (!book.priceRangeCheck(price, side)) {
            event.setPriceRejectedResult();
            event.incResultCount();
            return;
        }
        if (side == Side.BUY) {
            // BUY: walk the ASK side
            handleBuy(book, remaining, price, clientId, orderId, event);
        } else {
            // SELL: walk the BID side
            handleSell(book, remaining, price, clientId, orderId, event);
        }
    }

    private void handleBuy(OrderBook book, long remaining, long price, long clientId, long orderId, OrderEvent event) {
        PriceLevel bestAsk = book.bestAskLevel();

        while (remaining > 0 && bestAsk != null && bestAsk.getPriceTicks() <= price) {
            long bestAskClientId = bestAsk.peekHeadClientId();
            if (bestAskClientId < 0) break;

            // Self-trade check
            if (bestAskClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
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
        if (remaining > 0 && !event.isCancelled()) {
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

        while (remaining > 0 && bestBid != null && bestBid.getPriceTicks() >= price) {
            long bestBidClientId = bestBid.peekHeadClientId();
            if (bestBidClientId < 0) break;

            if (bestBidClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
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
        if (remaining > 0 && !event.isCancelled()) {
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
