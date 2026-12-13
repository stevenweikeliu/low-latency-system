package com.vampireteeth.trading;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

// This is an on-heap implementation of the order book
// no performance tuning is done here

public class OnHeapOrderBook implements OrderBook {
    // Bid side: reverse order (highest price = best)
    private final TreeMap<Long, ArrayDeque<Order>> bids = new TreeMap<>(Collections.reverseOrder());
    // Ask side: natural order (lowest price = best)
    private final TreeMap<Long, ArrayDeque<Order>> asks = new TreeMap<>();

    @Override
    public long bestBid() {
        return bids.isEmpty() ? Long.MAX_VALUE : bids.firstKey();
    }

    @Override
    public long bestAsk() {
        return asks.isEmpty() ? Long.MIN_VALUE : asks.firstKey();
    }


    @Override
    public void insertNewOrder(long orderId, long clientId, long price, long remaining, long seq, int side) {
        Order order = new Order();
        order.set(orderId, clientId, price, remaining, seq, side);
        this.insert(order);
    }

    private void insert(Order order) {
        TreeMap<Long, ArrayDeque<Order>> book = (order.side == 0) ? bids : asks;
        book.computeIfAbsent(order.priceTicks, k -> new ArrayDeque<>()).addLast(order);
    }

    private Order takeOrder(TreeMap<Long, ArrayDeque<Order>> asksOrBids, long best) {
        ArrayDeque<Order> queue = asksOrBids.get(best);
        Order order = queue.pollFirst();
        if (queue.isEmpty()) asksOrBids.remove(best);
        return order;
    }

    private Order peekOrder(TreeMap<Long, ArrayDeque<Order>> asksOrBids, long best) {
        ArrayDeque<Order> queue = asksOrBids.get(best);
        Order order = queue.peekFirst();
        if (queue.isEmpty()) asksOrBids.remove(best);
        return order;
    }

    @Override
    public long bestAskClientId() {
        if (asks.isEmpty()) return -1L;
        long best = asks.firstKey();
        var order = peekOrder(asks, best);
        return order.clientId;
    }

    @Override
    public long bestAskOrderId() {
        if (asks.isEmpty()) return -1L;
        long best = asks.firstKey();
        var order = peekOrder(asks, best);
        return order.orderId;
    }

    @Override
    public long bestAskOrderQuantity() {
        if (asks.isEmpty()) return -1L;
        long best = asks.firstKey();
        var order = peekOrder(asks, best);
        return order.quantity;
    }

    @Override
    public long bestAskPriceTicks() {
        if (asks.isEmpty()) return -1L;
        long best = asks.firstKey();
        var order = peekOrder(asks, best);
        return order.priceTicks;
    }

    @Override
    public long bestBidClientId() {
        if (bids.isEmpty()) return -1L;
        long best = bids.firstKey();
        var order = peekOrder(bids, best);
        return order.clientId;
    }

    @Override
    public long bestBidOrderId() {
        if (bids.isEmpty()) return -1L;
        long best = bids.firstKey();
        var order = peekOrder(bids, best);
        return order.orderId;
    }

    @Override
    public long bestBidOrderQuantity() {
        if (bids.isEmpty()) return -1L;
        long best = bids.firstKey();
        var order = peekOrder(bids, best);
        return order.quantity;
    }

    @Override
    public long bestBidPriceTicks() {
        if (bids.isEmpty()) return -1L;
        long best = bids.firstKey();
        var order = peekOrder(bids, best);
        return order.priceTicks;
    }

    @Override
    public void updateBestAsk(long quantity) {
        var best = asks.firstKey();
        if (quantity == 0) {
            takeOrder(asks, best); // removes the order
            return;
        }
        var order = peekOrder(asks, best);
        order.quantity = quantity;
    }

    @Override
    public void updateBestBid(long quantity) {
        var best = bids.firstKey();
        if (quantity == 0) {
            takeOrder(bids, best); // removes the order
            return;
        }
        var order = peekOrder(bids, best);
        order.quantity = quantity;
    }

    @Override
    public boolean priceRangeCheck(long price, int side) {
        return true;
    }

    // For testing / debugging
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append("BIDS:");
        for (Map.Entry<Long, ArrayDeque<Order>> e : bids.entrySet()) {
            sb.append("\n  ").append(e.getKey());
            for (Order o : e.getValue()) sb.append(" [").append(o.orderId).append("(").append(o.quantity).append(")");
            sb.append("]");
        }
        sb.append("\nASKS:");
        for (Map.Entry<Long, ArrayDeque<Order>> e : asks.entrySet()) {
            sb.append("\n  ").append(e.getKey());
            for (Order o : e.getValue()) sb.append(" [").append(o.orderId).append("(").append(o.quantity).append(")");
            sb.append("]");
        }
        return sb.toString();
    }
}
