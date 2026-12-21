package com.vampireteeth.trading;

import org.agrona.collections.IntArrayQueue;
import org.agrona.collections.Long2LongHashMap;

import java.util.Arrays;

/**
 * Zero-allocation order book backed by pooled {@link PriceLevel}s and an intrusive order index.
 *
 * <p><strong>Resting-order location packing.</strong> Each resting order is addressed by a
 * single non-negative {@code long} packed into three fields:
 *
 * <pre>
 * | high bits ... | bit SIDE_SHIFT | LEVEL_BITS ... | SLOT_BITS ... |
 * |      unused   |      side      | levelPoolIdx   |     slot      |
 * </pre>
 *
 * <ul>
 *   <li>{@code slot}: index of the order in its {@link PriceLevel}'s {@link OrderList},
 *       width derived from {@link OrderList#CAPACITY}.</li>
 *   <li>{@code levelPoolIdx}: index of the {@link PriceLevel} in {@link #levelPool},
 *       width derived from {@link #LEVEL_POOL_CAPACITY}.</li>
 *   <li>{@code side}: one bit ({@link Side#BUY} or {@link Side#SELL}) stored above the
 *       level index.</li>
 * </ul>
 *
 * The field widths and shifts are derived from the storage capacities with
 * {@link Integer#numberOfTrailingZeros(int)} rather than hardcoded constants. Changing a
 * power-of-two capacity therefore moves the fields automatically and keeps all masks
 * consistent. The static initializer rejects non-power-of-two capacities or a layout that
 * would set the sign bit, preserving {@code -1} as the missing-location sentinel. Locations
 * are an in-memory-only lookup detail: they are never written to the journal or exposed to
 * other threads.
 */
public class ZeroAllocationOrderBook implements OrderBook {

    private static final int MAX_PRICE_LEVELS = 1 << 12; // 64 * 64
    private static final int MAX_PRICE_INDEXES = BitSet3LevelIndexPriceBook.MAX_ALLOWED_INDEX;
    private static final int LEVEL_POOL_CAPACITY = MAX_PRICE_LEVELS * 2;
    private static final int INITIAL_ORDER_INDEX_CAPACITY = 1 << 12;
    private static final float ORDER_INDEX_LOAD_FACTOR = 0.65f;
    private static final long MISSING_LOCATION = -1L;

    // Location bit layout derived from the current storage capacities (see class Javadoc).
    private static final int SLOT_BITS = Integer.numberOfTrailingZeros(OrderList.CAPACITY);
    private static final int LEVEL_BITS = Integer.numberOfTrailingZeros(LEVEL_POOL_CAPACITY);
    private static final int SIDE_SHIFT = SLOT_BITS + LEVEL_BITS;
    private static final long SLOT_MASK = (1L << SLOT_BITS) - 1L;
    private static final long LEVEL_MASK = (1L << LEVEL_BITS) - 1L;

    static {
        if (Integer.bitCount(OrderList.CAPACITY) != 1 || OrderList.CAPACITY <= 0
                || Integer.bitCount(LEVEL_POOL_CAPACITY) != 1 || LEVEL_POOL_CAPACITY <= 0) {
            throw new ExceptionInInitializerError(
                    "OrderList and level pool capacities must be positive powers of two");
        }
        if (SIDE_SHIFT >= Long.SIZE - 1) {
            throw new ExceptionInInitializerError(
                    "Packed order location would overflow a non-negative long: SIDE_SHIFT="
                            + SIDE_SHIFT);
        }
    }

    private static final IllegalArgumentException PRICE_OUT_OF_RANGE =
            StacklessExceptions.illegalArgument("Price index is out of range");

    // Direct price-index -> level-index lookup. A negative value means no level exists.
    private final int[] bidLevelIndexByPrice = new int[MAX_PRICE_INDEXES];
    private final int[] askLevelIndexByPrice = new int[MAX_PRICE_INDEXES];

    private final long minPriceTick;
    private final BitSet3LevelIndexPriceBook priceBook; // 64 * 64 * 64 priceTick indexes

    // Resting order lookup: orderId -> packed location. Rare rehash allocation is accepted
    // for now; strict zero-allocation could later replace this with a custom pre-sized table.
    private final Long2LongHashMap orderIndex =
            new Long2LongHashMap(INITIAL_ORDER_INDEX_CAPACITY, ORDER_INDEX_LOAD_FACTOR,
                    MISSING_LOCATION);

    // Reusable pool of PriceLevel objects to avoid allocations at runtime
    private int bidLevelCount = 0;
    private int askLevelCount = 0;
    private final PriceLevel[] levelPool = new PriceLevel[LEVEL_POOL_CAPACITY];
    private final IntArrayQueue levelIdxQueue = new IntArrayQueue(LEVEL_POOL_CAPACITY, -1);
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
        long location;
        if (side == Side.BUY) {
            // BUY
            location = insertBuy(orderId, clientId, price, qty);
        } else {
            // SELL
            location = insertSell(orderId, clientId, price, qty);
        }
        if (location != MISSING_LOCATION) {
            // Active order ids are unique per book; never overwrite an existing entry.
            orderIndex.putIfAbsent(orderId, location);
        }
    }

    private long insertSell(long orderId, long clientId, long price, long qty) {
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
        int slot = levelPool[idx].addOrderSlot(orderId, qty, clientId);
        return slot < 0 ? MISSING_LOCATION : packLocation(Side.SELL, idx, slot);
    }

    private long insertBuy(long orderId, long clientId, long price, long qty) {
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
        int slot = levelPool[idx].addOrderSlot(orderId, qty, clientId);
        return slot < 0 ? MISSING_LOCATION : packLocation(Side.BUY, idx, slot);
    }

    private static long packLocation(int side, int levelPoolIdx, int slot) {
        return ((long) (side & 1) << SIDE_SHIFT)
                | ((long) levelPoolIdx << SLOT_BITS)
                | (slot & SLOT_MASK);
    }

    private static int sideOf(long location) {
        return (int) ((location >>> SIDE_SHIFT) & 1L);
    }

    private static int levelPoolIdxOf(long location) {
        return (int) ((location >>> SLOT_BITS) & LEVEL_MASK);
    }

    private static int slotOf(long location) {
        return (int) (location & SLOT_MASK);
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
        if (quantity == 0) {
            long orderId = priceLevel.peekHeadOrderId();
            priceLevel.updateHeadQuantity(0);
            orderIndex.remove(orderId);
        } else {
            priceLevel.updateHeadQuantity(quantity);
        }
        if (priceLevel.isEmpty()) {
            releaseEmptyLevel(priceLevel, Side.SELL);
        }
    }

    @Override
    public void updateBestBid(long quantity) {
        PriceLevel priceLevel = bestBidPriceLevel;
        if (priceLevel == null) return;
        if (quantity == 0) {
            long orderId = priceLevel.peekHeadOrderId();
            priceLevel.updateHeadQuantity(0);
            orderIndex.remove(orderId);
        } else {
            priceLevel.updateHeadQuantity(quantity);
        }
        if (priceLevel.isEmpty()) {
            releaseEmptyLevel(priceLevel, Side.BUY);
        }
    }

    private void releaseEmptyLevel(PriceLevel priceLevel, int side) {
        int priceIndex = priceIndex(priceLevel.getPriceTicks());
        if (side == Side.BUY) {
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
        } else {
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
    public boolean priceRangeCheck(long price, int side) {
        var priceIndex = (int)price - minPriceTick;
        return priceIndex >= 0 && priceIndex < BitSet3LevelIndexPriceBook.MAX_ALLOWED_INDEX;
    }

    @Override
    public long findOrder(long orderId) {
        return orderIndex.get(orderId);
    }

    @Override
    public long orderPrice(long location) {
        return levelPool[levelPoolIdxOf(location)].getPriceTicks();
    }

    @Override
    public int orderSide(long location) {
        return sideOf(location);
    }

    @Override
    public long orderQuantity(long location) {
        return levelPool[levelPoolIdxOf(location)].quantityAt(slotOf(location));
    }

    @Override
    public void updateOrderQuantity(long location, long newQuantity) {
        levelPool[levelPoolIdxOf(location)].updateQuantity(slotOf(location), newQuantity);
    }

    @Override
    public void moveOrderToTail(long location) {
        levelPool[levelPoolIdxOf(location)].moveToTail(slotOf(location));
    }

    @Override
    public boolean cancelOrder(long orderId) {
        long location = orderIndex.get(orderId);
        if (location == MISSING_LOCATION) {
            return false;
        }
        int side = sideOf(location);
        int levelPoolIdx = levelPoolIdxOf(location);
        int slot = slotOf(location);
        PriceLevel priceLevel = levelPool[levelPoolIdx];
        priceLevel.removeSlot(slot);
        orderIndex.remove(orderId);
        if (priceLevel.isEmpty()) {
            releaseEmptyLevel(priceLevel, side);
        }
        return true;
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