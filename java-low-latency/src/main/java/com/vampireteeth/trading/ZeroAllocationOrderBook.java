package com.vampireteeth.trading;

import org.agrona.collections.Long2LongHashMap;

import java.util.Arrays;

// This is a zero-allocation implementation of the order book
// using Agrona data structures

public class ZeroAllocationOrderBook implements OrderBook {

    private static final int MAX_PRICE_LEVELS = 256;
    private static final int PRICE_LEVEL_MAP_MAX_CAPACITY = 1 << 12; // 4096
    // Bid side: reverse order (highest price = best)
    private final Long2LongHashMap bids = new Long2LongHashMap(PRICE_LEVEL_MAP_MAX_CAPACITY, 0.6f, -1);

    // Ask side: natural order (lowest price = best)
    private final Long2LongHashMap asks = new Long2LongHashMap(PRICE_LEVEL_MAP_MAX_CAPACITY, 0.6f, -1);

    // --- 2. Sorted Flat Primitive Arrays for Top-of-Book Iteration ---
    private final long[] bidPrices = new long[MAX_PRICE_LEVELS];
    private final long[] askPrices = new long[MAX_PRICE_LEVELS];

    private int bidLevelCount = 0;
    private int askLevelCount = 0;

    // Reusable pool of PriceLevel objects to avoid allocations at runtime
    private final PriceLevel[] levelPool = new PriceLevel[MAX_PRICE_LEVELS * 2];
    private final boolean[] isLevelUsed = new boolean[MAX_PRICE_LEVELS * 2];

    public ZeroAllocationOrderBook() {
        for (int i = 0; i < levelPool.length; i++) {
            levelPool[i] = new PriceLevel();
        }
        Arrays.fill(isLevelUsed, false);

        Arrays.fill(bidPrices, Long.MIN_VALUE);

        Arrays.fill(askPrices, Long.MAX_VALUE);
    }

    @Override
    public long bestBid() {
        return bidLevelCount == 0 ? Long.MAX_VALUE: bidPrices[0];
    }

    @Override
    public long bestAsk() {
        return askLevelCount == 0 ? Long.MIN_VALUE : askPrices[0];
    }

    @Override
    public void insertNewOrder(long orderId, long clientId, long price, long qty, long seq, int side) {
        if (side == 0) {
            // BUY
            // get priceLevel from bids map
            int idx = (int)bids.get(price);
            if (idx < 0) {
                // get a new price level from pool
                idx = acquirePriceLevelIdx();
                if (idx < 0) {
                    // full
                    throw new RuntimeException("All price level are used in the pool");
                }
                levelPool[idx].reset(price);
                // put the price level into bids map
                bids.put(price, idx);
            }
            // put the price into bidPrices as sorted
            bidLevelCount++;
            putInBidPricesAsSorted(bidLevelCount, price);
            // Add order to the priceLevel
            levelPool[idx].addOrder(orderId, qty, clientId);
        } else {
            // SELL
            // get priceLevel from asks map
            var idx = (int)asks.get(price);
            if (idx < 0) {
                // get a new price level from pool
                idx = acquirePriceLevelIdx();
                if (idx < 0) {
                    // full
                    throw new RuntimeException("All price level are used in the pool");
                }
                levelPool[idx].reset(price);
                // put the price level into asks map
                asks.put(price, idx);
            }
            // put the price into bidPrices as sorted
            askLevelCount++;
            putInAskPricesAsSorted(askLevelCount, price);
            // Add order to the priceLevel
            levelPool[idx].addOrder(orderId, qty, clientId);
        }
    }

    private int acquirePriceLevelIdx() {
        for (int i = 0; i < levelPool.length; i++) {
            if (!isLevelUsed[i]) {
                isLevelUsed[i] = true;
                return i;
            }
        }
        return -1;
    }

    private void releasePriceLevelIdx(int idx) {
        isLevelUsed[idx] = false;
    }

    private void putInBidPricesAsSorted(int count, long price) {
        long[] prices = bidPrices;
        int pos = 0;
        while (pos < count && prices[pos] > price) {
            pos++;
        }
        if (prices[pos] == price) {
            // the price exist, no need to put in
            return;
        }
        if (pos < count) {
            System.arraycopy(prices, pos, prices, pos+1, count-pos);
            prices[pos] = price;
        }
    }

    private void removeFromBidPrices(int count, long price) {
        long[] prices = bidPrices;
        int pos = 0;
        while (pos < count && prices[pos] > price) {
            pos++;
        }
        if (prices[pos] != price) {
            // the price does not exist, no need to remove
            return;
        }
        if (pos < count) {
            System.arraycopy(prices, pos+1, prices, pos, count-pos);
        }
    }

    private void putInAskPricesAsSorted(int count, long price) {
        long[] prices = askPrices;
        int pos = 0;
        while (pos < count && prices[pos] < price) {
            pos++;
        }
        if (prices[pos] == price) {
            // the price exist, no need to put in
            return;
        }
        if (pos < count) {
            System.arraycopy(prices, pos, prices, pos+1, count-pos);
            prices[pos] = price;
        }
    }

    private void removeFromAskPrices(int count, long price) {
        long[] prices = askPrices;
        int pos = 0;
        while (pos < count && prices[pos] > price) {
            pos++;
        }
        if (prices[pos] != price) {
            // the price does not exist, no need to remove
            return;
        }
        if (pos < count) {
            System.arraycopy(prices, pos+1, prices, pos, count-pos);
        }
    }

    @Override
    public long bestAskClientId() {
        var priceLevel = getBestAskPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.peekHeadClientId();
    }

    @Override
    public long bestAskOrderId() {
        var priceLevel = getBestAskPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.peekHeadOrderId() ;
    }

    @Override
    public long bestAskOrderQuantity() {
        var priceLevel = getBestAskPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.peekHeadQuantity() ;
    }

    @Override
    public long bestAskPriceTicks() {
        var priceLevel = getBestAskPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.getPriceTicks() ;
    }

    @Override
    public long bestBidClientId() {
        var priceLevel = getBestBidPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.peekHeadClientId();
    }

    @Override
    public long bestBidOrderId() {
        var priceLevel = getBestBidPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.peekHeadOrderId();
    }

    @Override
    public long bestBidOrderQuantity() {
        var priceLevel = getBestBidPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.peekHeadQuantity();
    }

    @Override
    public long bestBidPriceTicks() {
        var priceLevel = getBestBidPriceLevel();
        if (priceLevel == null) return -1;
        return priceLevel.getPriceTicks();
    }

    @Override
    public void updateBestAsk(long quantity) {
        var priceLevel = getBestAskPriceLevel();
        if (priceLevel == null) return;
        priceLevel.updateHeadQuantity(quantity);
        if (priceLevel.isEmpty()) {
            var price = priceLevel.getPriceTicks();
            // remove the priceLevel from the asks map
            var idx = (int)asks.remove(price);
            // remove the price from the ask prices
            removeFromAskPrices(askLevelCount, price);
            askLevelCount--;
            // put the priceLevel into the pool
            releasePriceLevelIdx(idx);
        }
    }

    @Override
    public void updateBestBid(long quantity) {
        var priceLevel = getBestBidPriceLevel();
        if (priceLevel == null) return;
        priceLevel.updateHeadQuantity(quantity);
        if (priceLevel.isEmpty()) {
            var price = priceLevel.getPriceTicks();
            // remove the priceLevel from the bids map
            var idx = (int)bids.remove(price);
            // remove the price from the bids prices
            removeFromBidPrices(askLevelCount, price);
            bidLevelCount--;
            // put the priceLevel into the pool
            releasePriceLevelIdx(idx);
        }
    }

    private PriceLevel getBestBidPriceLevel() {
        long best = bestBid();
        if (best == Long.MAX_VALUE) return null;
        var idx = (int)bids.get(best);
        if (idx < 0) return null;
        return levelPool[idx];
    }

    private PriceLevel getBestAskPriceLevel() {
        long best = bestAsk();
        if (best == 0) return null;
        var idx = (int)asks.get(best);
        if (idx < 0) return null;
        return levelPool[idx];
    }
}
