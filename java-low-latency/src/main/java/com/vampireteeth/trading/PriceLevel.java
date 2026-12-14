package com.vampireteeth.trading;


import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * High-performance, zero-allocation PriceLevel tracking orders at a single price point.
 * Uses parallel primitive arrays in a ring buffer layout to maintain FIFO order.
 */
public class PriceLevel {

    // Power of 2 buffer capacity for fast bitwise masking
    private static final int CAPACITY = 1 << 9; // 512
    private static final int MASK = CAPACITY - 1;

    private long priceTicks;
    private long totalVolume;

    // Parallel primitive arrays (Structure of Arrays)
    // private final long[] orderIds = new long[CAPACITY];
    // private final long[] quantities = new long[CAPACITY];
    // private final long[] clientIds = new long[CAPACITY];

    // Single off-heap array to represent orders
    private static final int LEN_ORDER_MSG_SFT = 6; // 64 bytes to align with 64-bytes cache line
    private static final int OFF_ORDER_ID = 0;
    private static final int OFF_QTY = 8;
    private static final int OFF_CLIENT_ID = 16;
    private final MemorySegment orderData = Arena.ofAuto()
            .allocate(CAPACITY << LEN_ORDER_MSG_SFT, 64);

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
        var i = tail;
        // orderIds[i] = orderId;
        // quantities[i] = quantity;
        // clientIds[i] = clientId;
        var b = i << LEN_ORDER_MSG_SFT;
        this.orderData.set(ValueLayout.JAVA_LONG, b+OFF_ORDER_ID, orderId);
        this.orderData.set(ValueLayout.JAVA_LONG, b+OFF_QTY, quantity);
        this.orderData.set(ValueLayout.JAVA_LONG, b+OFF_CLIENT_ID, clientId);
        tail = (i + 1) & MASK; // Fast bitwise modulo
        count++;
        totalVolume += quantity;
        return true;
    }

    /**
     * Reduces quantity at the head of the queue during trade execution/matching.
     */
    public void updateHeadQuantity(long qty) {
        var i = head;
        var b = i << LEN_ORDER_MSG_SFT;
        // var qty0 = quantities[i];
        var qty0 = this.orderData.get(ValueLayout.JAVA_LONG, b+OFF_QTY);
        var filledQty = qty0 - qty;
        // quantities[i] = qty;
        this.orderData.set(ValueLayout.JAVA_LONG, b+OFF_QTY, qty);
        totalVolume -= filledQty;
        if (qty == 0) {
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
    public long getPriceTicks() {
        return priceTicks;
    }

    public long getTotalVolume() {
        return totalVolume;
    }

    public boolean isEmpty() {
        return count == 0;
    }

    public int getOrderCount() {
        return count;
    }

    public long peekHeadOrderId() {
        var i = head;
        var base = i << LEN_ORDER_MSG_SFT;
        return this.orderData.get(ValueLayout.JAVA_LONG, base+OFF_ORDER_ID);
        // return orderIds[i];
    }

    public long peekHeadQuantity() {
        var i = head;
        var base = i << LEN_ORDER_MSG_SFT;
        return this.orderData.get(ValueLayout.JAVA_LONG, base+OFF_QTY);
        // return quantities[i];
    }

    public long peekHeadClientId() {
        var i = head;
        var base = i << LEN_ORDER_MSG_SFT;
        return this.orderData.get(ValueLayout.JAVA_LONG, base+OFF_CLIENT_ID);
        // return clientIds[head];
    }
}
