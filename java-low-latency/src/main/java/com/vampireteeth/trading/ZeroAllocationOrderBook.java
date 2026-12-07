package com.vampireteeth.trading;

import org.agrona.collections.IntArrayQueue;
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
    private final IntArrayQueue levelIdxQueue = new IntArrayQueue(MAX_PRICE_LEVELS * 2, -1);

    public ZeroAllocationOrderBook() {
        for (int i = 0; i < levelPool.length; i++) {
            levelPool[i] = new PriceLevel();
            levelIdxQueue.offerInt(i);
        }
        Arrays.fill(bidPrices, Integer.MAX_VALUE);

        Arrays.fill(askPrices, Integer.MAX_VALUE);
    }

    @Override
    public long bestBid() {
        return bidLevelCount == 0 ? Long.MAX_VALUE: bidPrices[bidLevelCount-1];
    }

    @Override
    public long bestAsk() {
        return askLevelCount == 0 ? Long.MIN_VALUE : askPrices[0];
    }

    @Override
    public void insertNewOrder(long orderId, long clientId, long price, long qty, long seq, int side) {
        if (side == 0) {
            // BUY
            insertBuy(orderId, clientId, price, qty);
        } else {
            // SELL
            insertSell(orderId, clientId, price, qty);
        }
    }

    private void insertSell(long orderId, long clientId, long price, long qty) {
        // get priceLevel from asks map
        var idx = (int)asks.get(price);
        if (idx < 0) {
            // get a new price level from pool
            idx = acquirePriceLevelIdx();
            if (idx < 0) {
                // full
                throw OrderBook.PRICE_LEVEL_POOL_FULL;
            }
            if (askLevelCount == MAX_PRICE_LEVELS) {
                // Nothing will be done for now
                throw OrderBook.ASK_PRICE_ARRAY_FULL;
            }
            levelPool[idx].reset(price);
            // put the price level into asks map
            if (!asks.containsKey(price)) {
                asks.put(price, idx);
                askLevelCount++;
                // put the price into askPrices as sorted
                putInPricesAsSorted(askPrices, askLevelCount, price);
            }
        }
        // Add order to the priceLevel
        levelPool[idx].addOrder(orderId, qty, clientId);
    }

    private void insertBuy(long orderId, long clientId, long price, long qty) {
        // get priceLevel from bids map
        int idx = (int)bids.get(price);
        if (idx < 0) {
            // get a new price level from pool
            idx = acquirePriceLevelIdx();
            if (idx < 0) {
                // full
                throw OrderBook.PRICE_LEVEL_POOL_FULL;
            }
            if (bidLevelCount == MAX_PRICE_LEVELS) {
                // Nothing will be done for now
                throw OrderBook.BID_PRICE_ARRAY_FULL;
            }
            levelPool[idx].reset(price);
            // put the price level into bids map
            if (!bids.containsKey(price)) {
                bids.put(price, idx);
                bidLevelCount++;
                // put the price into bidPrices as sorted
                putInPricesAsSorted(bidPrices, bidLevelCount, price);
            }
        }
        // Add order to the priceLevel
        levelPool[idx].addOrder(orderId, qty, clientId);
    }

    private int acquirePriceLevelIdx() {
        var i = levelIdxQueue.pollInt();
        if (i < 0) {
            return -1;
        }
        return i;
    }

    private void releasePriceLevelIdx(int idx) {
        levelPool[idx].reset(0);
        levelIdxQueue.offerInt(idx);
    }

    private int linearSearchPosInSortedPrices(long[] prices, int count, long price) {
        int pos = 0;
        while (pos < count && prices[pos] < price) {
            pos++;
        }
        return pos;
    }

    private int binarySearchPosInSortedPrices(long[] prices, int count, long price) {
        int r = Arrays.binarySearch(prices, 0, count, price);
        if (r < 0) {
            return -(r + 1); // returns the insertion point for the new price
        }
        return r; // r >= 0, meaning the price is already in the price
    }

    private void putInPricesAsSorted(long[] prices, int count, long price) {
        // int pos = linearSearchPosInSortedPrices(prices, count, price);
        int pos = binarySearchPosInSortedPrices(prices, count, price);
        if (prices[pos] == price) {
            // price is already there, no need to put in
            return;
        }
        // Found a slot
        if (pos < count - 1) {
            System.arraycopy(prices, pos, prices, pos + 1, count - 1 - pos);
        }
        prices[pos] = price;
    }

    private void removeFromPrices(long[] prices, int count, long price) {
        // int pos = linearSearchPosInSortedPrices(prices, count, price);
        int pos = binarySearchPosInSortedPrices(prices, count, price);
        if (prices[pos] != price) {
            // price is not in the prices, no need to remove
            return;
        }
        // Found a slot
        if (pos < count - 1) {
            System.arraycopy(prices, pos + 1, prices, pos, count - 1 - pos);
        }
        if (pos == count - 1) {
            prices[pos] = -1;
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
            removeFromPrices(askPrices, askLevelCount, price);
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
            removeFromPrices(bidPrices, bidLevelCount, price);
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
