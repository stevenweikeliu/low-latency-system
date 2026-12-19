package com.vampireteeth.trading;

/**
 * Applies one order event to a single order book on the matching thread.
 * Stateless and allocation-free; callers resolve the book by symbol.
 */
final class OrderMatcher {

    void match(OrderBook book, OrderEvent event) {
        switch (event.action()) {
            case 0: // NEW
                handleNew(book, event);
                break;
            case 1: // CANCEL
                // TODO: remove from book by orderId
                event.setCancelled();
                event.incResultCount();
                break;
            case 2: // REPLACE
                // TODO: cancel + re-insert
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
        if (side == 0) {
            // BUY: walk the ASK side
            handleBuy(book, remaining, price, clientId, orderId, event);
        } else {
            // SELL: walk the BID side
            handleSell(book, remaining, price, clientId, orderId, event);
        }
    }

    private void handleBuy(OrderBook book, long remaining, long price, long clientId, long orderId, OrderEvent event) {
        var bestAsk = book.bestAsk();
        var bestAskClientId = book.bestAskClientId();
        var bestAskOrderId = book.bestAskOrderId();
        var bestAskQuantity = book.bestAskOrderQuantity();
        var bestAskPriceTicks = book.bestAskPriceTicks();

        while (remaining > 0 && bestAsk <= price) {
            if (bestAskClientId < 0) break;

            // Self-trade check
            if (bestAskClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
                break;
            }

            long fillQty = Math.min(remaining, bestAskQuantity);
            remaining -= fillQty;
            var balanceQty = bestAskQuantity - fillQty;
            book.updateBestAsk(balanceQty);
            event.setExecutionResult(bestAskPriceTicks, fillQty, bestAskOrderId, bestAskClientId);
            event.incResultCount();
            if (balanceQty == 0) {
                bestAsk = book.bestAsk();
                bestAskClientId = book.bestAskClientId();
                bestAskOrderId = book.bestAskOrderId();
                bestAskQuantity = book.bestAskOrderQuantity();
                bestAskPriceTicks = book.bestAskPriceTicks();
            }
        }
        // Residual rests on the bid side
        if (remaining > 0 && !event.isCancelled()) {
            try {
                book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), 0);
                event.setNewOrderResult();
                event.incResultCount();
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
            }
        }
    }

    private void handleSell(OrderBook book, long remaining, long price, long clientId, long orderId, OrderEvent event) {
        var bestBid = book.bestBid();
        var bestBidClientId = book.bestBidClientId();
        var bestBidOrderId = book.bestBidOrderId();
        var bestBidQuantity = book.bestBidOrderQuantity();
        var bestBidPriceTicks = book.bestBidPriceTicks();

        while (remaining > 0 && bestBid >= price) {
            if (bestBidClientId < 0) break;

            if (bestBidClientId == clientId) {
                event.setSelfTradeRejectedResult();
                event.incResultCount();
                break;
            }

            long fillQty = Math.min(remaining, bestBidQuantity);
            remaining -= fillQty;
            var balanceQty = bestBidQuantity - fillQty;
            book.updateBestBid(balanceQty);
            event.setExecutionResult(bestBidPriceTicks, fillQty, bestBidOrderId, bestBidClientId);
            event.incResultCount();
            if (balanceQty == 0) {
                bestBid = book.bestBid();
                bestBidClientId = book.bestBidClientId();
                bestBidOrderId = book.bestBidOrderId();
                bestBidQuantity = book.bestBidOrderQuantity();
                bestBidPriceTicks = book.bestBidPriceTicks();
            }
        }
        if (remaining > 0 && !event.isCancelled()) {
            try {
                book.insertNewOrder(orderId, clientId, price, remaining, event.seq(), 1);
                event.setNewOrderResult();
                event.incResultCount();
            } catch (RuntimeException e) {
                // TODO need to log properly as orderRejected
            }
        }
    }
}
