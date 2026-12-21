package com.vampireteeth.trading;

import org.agrona.collections.IntArrayQueue;

import java.util.Arrays;

// This is a zero-allocation implementation of the order book
// using Agrona data structures

public class ZeroAllocationOrderBook implements OrderBook {

    private static final int MAX_PRICE_LEVELS = 1 << 12; // 64 * 64
    private static final int MAX_PRICE_INDEXES = BitSet3LevelIndexPriceBook.MAX_ALLOWED_INDEX;

    private static final IllegalArgumentException PRICE_OUT_OF_RANGE =
            StacklessExceptions.illegalArgument("Price index is out of range");

    // Direct price-index -> level-index lookup. A negative value means no level exists.
    private final int[] bidLevelIndexByPrice = new int[MAX_PRICE_INDEXES];
    private final int[] askLevelIndexByPrice = new int[MAX_PRICE_INDEXES];

    private final long minPriceTick;
    private final BitSet3LevelIndexPriceBook priceBook; // 64 * 64 * 64 priceTick indexes


    // Reusable pool of PriceLevel objects to avoid allocations at runtime
    private int bidLevelCount = 0;
    private int askLevelCount = 0;
    private final PriceLevel[] levelPool = new PriceLevel[MAX_PRICE_LEVELS * 2];
    private final IntArrayQueue levelIdxQueue = new IntArrayQueue(MAX_PRICE_LEVELS * 2, -1);
    private PriceLevel bestBidPriceLevel;
    private PriceLevel bestAskPriceLevel;

    public ZeroAllocationOrderBook(long minPriceTick) {
        this.minPriceTick = minPriceTick;
        this.priceBook = new BitSet3LevelIndexPriceBook();
        Arrays.fill(bidLevelIndexByPrice, -1);
        Arrays.fill(askLevelIndexByPrice, -1);
        for (int i = 0; i < levelPool.length; i++) {
            levelPool[i] = new PriceLevel();
            levelIdxQueue.offerInt(i);
        }
    }

    @Override
    public long bestBid() {
        return bestBidPriceLevel == null ? Long.MIN_VALUE : bestBidPriceLevel.getPriceTicks();
    }

    @Override
    public long bestAsk() {
        return bestAskPriceLevel == null ? Long.MAX_VALUE : bestAskPriceLevel.getPriceTicks();
    }

    @Override
    public PriceLevel bestBidLevel() {
        return bestBidPriceLevel;
    }

    @Override
    public PriceLevel bestAskLevel() {
        return bestAskPriceLevel;
    }

    @Override
    public void insertNewOrder(long orderId, long clientId, long price, long qty, long seq, int side) {
        if (side == Side.BUY) {
            // BUY
            insertBuy(orderId, clientId, price, qty);
        } else {
            // SELL
            insertSell(orderId, clientId, price, qty);
        }
    }

    private void insertSell(long orderId, long clientId, long price, long qty) {
        int priceIndex = priceIndex(price);
        int idx = askLevelIndexByPrice[priceIndex];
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
            PriceLevel level = levelPool[idx];
            level.reset(price);
            askLevelIndexByPrice[priceIndex] = idx;
            askLevelCount++;
            priceBook.insertAsk(priceIndex);
            if (bestAskPriceLevel == null || price < bestAskPriceLevel.getPriceTicks()) {
                bestAskPriceLevel = level;
            }
        }
        // Add order to the priceLevel
        levelPool[idx].addOrder(orderId, qty, clientId);
    }

    private void insertBuy(long orderId, long clientId, long price, long qty) {
        int priceIndex = priceIndex(price);
        int idx = bidLevelIndexByPrice[priceIndex];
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
            PriceLevel level = levelPool[idx];
            level.reset(price);
            bidLevelIndexByPrice[priceIndex] = idx;
            bidLevelCount++;
            priceBook.insertBid(priceIndex);
            if (bestBidPriceLevel == null || price > bestBidPriceLevel.getPriceTicks()) {
                bestBidPriceLevel = level;
            }
        }
        // Add order to the priceLevel
        levelPool[idx].addOrder(orderId, qty, clientId);
    }

    private int priceIndex(long price) {
        int index = (int) (price - minPriceTick);
        if (index < 0 || index >= MAX_PRICE_INDEXES) {
            throw PRICE_OUT_OF_RANGE;
        }
        return index;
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

    @Override
    public long bestAskClientId() {
        return bestAskPriceLevel == null ? -1 : bestAskPriceLevel.peekHeadClientId();
    }

    @Override
    public long bestAskOrderId() {
        return bestAskPriceLevel == null ? -1 : bestAskPriceLevel.peekHeadOrderId();
    }

    @Override
    public long bestAskOrderQuantity() {
        return bestAskPriceLevel == null ? -1 : bestAskPriceLevel.peekHeadQuantity();
    }

    @Override
    public long bestAskPriceTicks() {
        return bestAskPriceLevel == null ? -1 : bestAskPriceLevel.getPriceTicks();
    }

    @Override
    public long bestBidClientId() {
        return bestBidPriceLevel == null ? -1 : bestBidPriceLevel.peekHeadClientId();
    }

    @Override
    public long bestBidOrderId() {
        return bestBidPriceLevel == null ? -1 : bestBidPriceLevel.peekHeadOrderId();
    }

    @Override
    public long bestBidOrderQuantity() {
        return bestBidPriceLevel == null ? -1 : bestBidPriceLevel.peekHeadQuantity();
    }

    @Override
    public long bestBidPriceTicks() {
        return bestBidPriceLevel == null ? -1 : bestBidPriceLevel.getPriceTicks();
    }

    @Override
    public void updateBestAsk(long quantity) {
        PriceLevel priceLevel = bestAskPriceLevel;
        if (priceLevel == null) return;
        priceLevel.updateHeadQuantity(quantity);
        if (priceLevel.isEmpty()) {
            int priceIndex = priceIndex(priceLevel.getPriceTicks());
            int idx = askLevelIndexByPrice[priceIndex];
            askLevelIndexByPrice[priceIndex] = -1;
            priceBook.removeAsk(priceIndex);
            askLevelCount--;
            releasePriceLevelIdx(idx);
            if (askLevelCount == 0) {
                bestAskPriceLevel = null;
            } else {
                bestAskPriceLevel = levelPool[askLevelIndexByPrice[priceBook.bestAsk()]];
            }
        }
    }

    @Override
    public void updateBestBid(long quantity) {
        PriceLevel priceLevel = bestBidPriceLevel;
        if (priceLevel == null) return;
        priceLevel.updateHeadQuantity(quantity);
        if (priceLevel.isEmpty()) {
            int priceIndex = priceIndex(priceLevel.getPriceTicks());
            int idx = bidLevelIndexByPrice[priceIndex];
            bidLevelIndexByPrice[priceIndex] = -1;
            priceBook.removeBid(priceIndex);
            bidLevelCount--;
            releasePriceLevelIdx(idx);
            if (bidLevelCount == 0) {
                bestBidPriceLevel = null;
            } else {
                bestBidPriceLevel = levelPool[bidLevelIndexByPrice[priceBook.bestBid()]];
            }
        }
    }

    @Override
    public boolean priceRangeCheck(long price, int side) {
        var priceIndex = (int)price - minPriceTick;
        return priceIndex >= 0 && priceIndex < BitSet3LevelIndexPriceBook.MAX_ALLOWED_INDEX;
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
        return (l0Idx << 6) | (63 - Long.numberOfLeadingZeros(bidsL0[l0Idx]));
    }

    public int bestAsk() {
        if (asksL2 == 0) {
            return Integer.MAX_VALUE;
        }
        var l1Idx = Long.numberOfTrailingZeros(asksL2);
        var l0Idx = (l1Idx << 6) | Long.numberOfTrailingZeros(asksL1[l1Idx]);
        return (l0Idx << 6) | Long.numberOfTrailingZeros(asksL0[l0Idx]);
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