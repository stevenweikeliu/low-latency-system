package com.vampireteeth.trading;

import org.agrona.collections.IntArrayQueue;
import org.agrona.collections.Long2LongHashMap;

import java.util.Arrays;

// This is a zero-allocation implementation of the order book
// using Agrona data structures

public class ZeroAllocationOrderBook implements OrderBook {

    private static final int MAX_PRICE_LEVELS = 1 << 12; // 64 * 64
    // Bid side: reverse order (highest price = best)
    private final Long2LongHashMap bids = new Long2LongHashMap(MAX_PRICE_LEVELS, 0.6f, -1);

    // Ask side: natural order (lowest price = best)
    private final Long2LongHashMap asks = new Long2LongHashMap(MAX_PRICE_LEVELS, 0.6f, -1);

    // --- 2. Sorted Flat Primitive Arrays for Top-of-Book Iteration ---
    private final long[] bidPrices = new long[MAX_PRICE_LEVELS];
    private final long[] askPrices = new long[MAX_PRICE_LEVELS];
    private final long minPriceTick;
    private final BitSet3LevelIndexPriceBook priceBook; // 64 * 64 * 64 priceTick indexes


    // Reusable pool of PriceLevel objects to avoid allocations at runtime
    private int bidLevelCount = 0;
    private int askLevelCount = 0;
    private final PriceLevel[] levelPool = new PriceLevel[MAX_PRICE_LEVELS * 2];
    private final IntArrayQueue levelIdxQueue = new IntArrayQueue(MAX_PRICE_LEVELS * 2, -1);

    public ZeroAllocationOrderBook(long minPriceTick) {
        this.minPriceTick = minPriceTick;
        Arrays.fill(bidPrices, Integer.MAX_VALUE);
        Arrays.fill(askPrices, Integer.MAX_VALUE);
        this.priceBook = new BitSet3LevelIndexPriceBook();
        for (int i = 0; i < levelPool.length; i++) {
            levelPool[i] = new PriceLevel();
            levelIdxQueue.offerInt(i);
        }
    }

    @Override
    public long bestBid() {
        // return bidLevelCount == 0 ? Long.MAX_VALUE: bidPrices[bidLevelCount-1];
        return bidLevelCount == 0 ? Long.MAX_VALUE: this.priceBook.bestBid() + minPriceTick;
    }

    @Override
    public long bestAsk() {
        // return askLevelCount == 0 ? Long.MIN_VALUE : askPrices[0];
        return askLevelCount == 0 ? Long.MIN_VALUE : this.priceBook.bestAsk() + minPriceTick;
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
                // putInPricesAsSorted(askPrices, askLevelCount, price);
                this.priceBook.insertAsk((int)(price - minPriceTick));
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
                // putInPricesAsSorted(bidPrices, bidLevelCount, price);
                this.priceBook.insertBid((int)(price - minPriceTick));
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
            // removeFromPrices(askPrices, askLevelCount, price);
            this.priceBook.removeAsk((int)(price-minPriceTick));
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
            // removeFromPrices(bidPrices, bidLevelCount, price);
            this.priceBook.removeBid((int)(price - minPriceTick));
            bidLevelCount--;
            // put the priceLevel into the pool
            releasePriceLevelIdx(idx);
        }
    }

    @Override
    public boolean priceRangeCheck(long price, int side) {
        var priceIndex = (int)price - minPriceTick;
        return priceIndex >= 0 && priceIndex < BitSet3LevelIndexPriceBook.MAX_ALLOWED_INDEX;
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

class BitSet3LevelIndexPriceBook {
    // We use 3 levels of storage to achieve O(1) best price retrieval, insertion and update
    // This book can contain maximum 64 * 64 * 64 price tick index
    // L0: long[4096] - each bit of the long indicates the corresponding price tick index
    // L1: long[64] - 64 * 64 (4096) bits totally; each bit of the long leads to the index of L0
    // L2: long - each bit (0-64) of the long leads to the index of L1

    // Bids best
    static final int L0_IDX_LIMIT = 1 << 12; // 4096;
    static final int L1_IDX_LIMIT = 1 << 6; // 64;
    static final int MAX_ALLOWED_INDEX = L0_IDX_LIMIT * L1_IDX_LIMIT;

    private final long[] bidsL0 = new long[L0_IDX_LIMIT];
    private final long[] bidsL1 = new long[L1_IDX_LIMIT];
    private long bidsL2 = 0L;

    // Asks best
    private final long[] asksL0 = new long[L0_IDX_LIMIT];
    private final long[] asksL1 = new long[L1_IDX_LIMIT];
    private long asksL2 = 0L;

    BitSet3LevelIndexPriceBook() {
        Arrays.fill(bidsL0, 0);
        Arrays.fill(bidsL1, 0);
        Arrays.fill(asksL0, 0);
        Arrays.fill(asksL1, 0);
    }

    public int bestBid() {
        if (bidsL2 == 0) {
            return Integer.MIN_VALUE;
        }
        var l1Idx = 63 - Long.numberOfLeadingZeros(bidsL2);
        var l0Idx = (l1Idx << 6) | (63 - Long.numberOfLeadingZeros(bidsL1[l1Idx]));
        var bestBid = (l0Idx << 6) | (63 - Long.numberOfLeadingZeros(bidsL0[l0Idx]));
        if (bestBid == 0) {
            return Integer.MIN_VALUE;
        }
        return bestBid;
    }

    public int bestAsk() {
        if (asksL2 == 0) {
            return Integer.MAX_VALUE;
        }
        var l1Idx = Long.numberOfTrailingZeros(asksL2);
        var l0Idx = (l1Idx << 6) | Long.numberOfTrailingZeros(asksL1[l1Idx]);
        var bestAsk = (l0Idx << 6) | Long.numberOfTrailingZeros(asksL0[l0Idx]);
        if (bestAsk == 0) {
            return Integer.MAX_VALUE;
        }
        return bestAsk;
    }

    public void insertBid(int priceIndex) {
        if (priceIndex >= MAX_ALLOWED_INDEX) {
            throw OrderBook.BID_PRICE_ARRAY_FULL;
        }
        var h = (priceIndex >>> 12) & 63;
        var m = (priceIndex >>> 6) & 63;
        var l = (priceIndex & 63);
        bidsL2 |= 1L << h;
        bidsL1[h] |= 1L << m;
        bidsL0[(h << 6)|m] |= 1L << l;
    }

    public void insertAsk(int priceIndex) {
        if (priceIndex >= MAX_ALLOWED_INDEX) {
            throw OrderBook.ASK_PRICE_ARRAY_FULL;
        }
        var h = (priceIndex >>> 12) & 63;
        var m = (priceIndex >>> 6) & 63;
        var l = (priceIndex & 63);
        asksL2 |= 1L << h;
        asksL1[h] |= 1L << m;
        asksL0[(h << 6)|m] |= 1L << l;
    }

    public void removeBid(int priceIndex) {
        var h = (priceIndex >>> 12) & 63;
        var m = (priceIndex >>> 6) & 63;
        var l = (priceIndex & 63);
        var l1Idx = h;
        var l0Idx = (h << 6) | m;
        bidsL0[l0Idx] &= ~(1L << l);
        if (bidsL0[l0Idx] == 0) {
            bidsL1[l1Idx] &= ~(1L << m);
        }
        if (bidsL1[l1Idx] == 0) {
            bidsL2 &= ~(1L << l1Idx);
        }
    }

    public void removeAsk(int priceIndex) {
        var h = (priceIndex >>> 12) & 63;
        var m = (priceIndex >>> 6) & 63;
        var l = (priceIndex & 63);
        var l1Idx = h;
        var l0Idx = (h << 6) | m;
        asksL0[l0Idx] &= ~(1L << l);
        if (asksL0[l0Idx] == 0) {
            asksL1[l1Idx] &= ~(1L << m);
        }
        if (asksL1[l1Idx] == 0) {
            asksL2 &= ~(1L << l1Idx);
        }
    }

    long[] bidsL0() {
        return bidsL0;
    }

    long[] bidsL1() {
        return bidsL1;
    }

    long bidsL2() {
        return bidsL2;
    }

    long[] asksL0() {
        return asksL0;
    }

    long[] asksL1() {
        return asksL1;
    }

    long asksL2() {
        return asksL2;
    }

}