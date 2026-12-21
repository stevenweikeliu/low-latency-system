package com.vampireteeth.trading;

import org.agrona.collections.IntArrayQueue;

/**
 * Fixed-capacity pool of preallocated {@link PriceLevel}s reused by pool index.
 *
 * <p>Not thread-safe; owned by the matching thread. {@link #acquire()}, {@link #release(int)},
 * and {@link #get(int)} are O(1) and allocation-free after construction.
 */
final class PriceLevelPool {

    private final PriceLevel[] levels;
    private final IntArrayQueue freeIndexes;

    PriceLevelPool(int capacity) {
        if (capacity <= 0) {
            throw StacklessExceptions.illegalArgument("PriceLevelPool capacity must be positive");
        }
        this.levels = new PriceLevel[capacity];
        this.freeIndexes = new IntArrayQueue(
                Math.max(capacity, IntArrayQueue.MIN_CAPACITY), -1);
        for (int i = 0; i < capacity; i++) {
            levels[i] = new PriceLevel();
            freeIndexes.offerInt(i);
        }
    }

    int capacity() {
        return levels.length;
    }

    int acquire() {
        return freeIndexes.pollInt();
    }

    void release(int index) {
        levels[index].reset(0L);
        freeIndexes.offerInt(index);
    }

    PriceLevel get(int index) {
        return levels[index];
    }
}
