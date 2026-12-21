package com.vampireteeth.trading;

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
        long bestBidPriceTicks = bestBid == null ? 0L : bestBid.getPriceTicks();
        boolean selfTradeCancelled = false;

        while (remaining > 0 && bestBid != null && bestBidPriceTicks >= price) {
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
