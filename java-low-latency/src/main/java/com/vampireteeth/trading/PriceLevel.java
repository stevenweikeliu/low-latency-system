package com.vampireteeth.trading;

import java.util.Arrays;

/**
 * High-performance, zero-allocation PriceLevel tracking orders at a single price point.
 * Uses parallel primitive arrays in a ring buffer layout to maintain FIFO order.
 */
public class PriceLevel {

    // Power of 2 buffer capacity for fast bitwise masking
    private static final int CAPACITY = 2 << 10; // 1024
    private static final int MASK = CAPACITY - 1;

    private long priceTicks;
    private long totalVolume;

    // Parallel primitive arrays (Structure of Arrays for L1 CPU cache locality)
    private final long[] orderIds = new long[CAPACITY];
    private final long[] quantities = new long[CAPACITY];
    private final long[] clientIds = new long[CAPACITY];


    // Ring buffer head and tail pointers
    private int head = 0;
    private int tail = 0;
    private int count = 0;

    public PriceLevel() {
        this.priceTicks = 0L;
        this.totalVolume = 0L;
    }

    /**
     * Resets state for pool reusability without triggering GC allocations.
     */
    public void reset(long priceTicks) {
        this.priceTicks = priceTicks;
        this.totalVolume = 0L;
        Arrays.fill(orderIds, 0L);
        Arrays.fill(quantities, 0L);
        Arrays.fill(clientIds, 0L);
        this.head = 0;
        this.tail = 0;
        this.count = 0;
    }

    /**
     * Appends a new limit order to the tail of the price level (FIFO).
     */
    public boolean addOrder(long orderId, long quantity, long clientId) {
        if (count >= CAPACITY) {
            return false; // Level queue capacity reached
        }
        orderIds[tail] = orderId;
        quantities[tail] = quantity;
        clientIds[tail] = clientId;
        tail = (tail + 1) & MASK; // Fast bitwise modulo
        count++;
        totalVolume += quantity;
        return true;
    }

    /**
     * Reduces quantity at the head of the queue during trade execution/matching.
     */
    public void updateHeadQuantity(long qty) {
        var filledQty = quantities[head] - qty;
        quantities[head] = qty;
        totalVolume -= filledQty;
        if (quantities[head] == 0) {
            removeHead();
        }
    }

    /**
     * Dequeues the head order when fully matched or cancelled.
     */
    public void removeHead() {
        if (count == 0) return;
        head = (head + 1) & MASK;
        count--;
    }

    // --- High-Speed Getters & Lookups (< 1 ns) ---
    public long getPriceTicks() { return priceTicks; }
    public long getTotalVolume() { return totalVolume; }
    public boolean isEmpty() { return count == 0; }
    public int getOrderCount() { return count; }
    public long peekHeadOrderId() { return orderIds[head]; }
    public long peekHeadQuantity() { return quantities[head]; }
    public long peekHeadClientId() { return clientIds[head]; }
}
