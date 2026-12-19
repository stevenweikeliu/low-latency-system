package com.vampireteeth.trading;

/**
 * High-performance, zero-allocation PriceLevel tracking orders at a single price point.
 * Uses a heap primitive array in a ring buffer layout to maintain FIFO order.
 */
public class PriceLevel {

    // Power of 2 buffer capacity for fast bitwise masking
    private static final int CAPACITY = 1 << 9; // 512
    private static final int MASK = CAPACITY - 1;

    private long priceTicks;
    private long totalVolume;

    // Three longs per ring slot: orderId, quantity, clientId.
    private static final int SLOT_WORDS = 3;
    private static final int OFF_ORDER_ID = 0;
    private static final int OFF_QTY = 1;
    private static final int OFF_CLIENT_ID = 2;
    private final long[] orderData = new long[CAPACITY * SLOT_WORDS];

    // Ring buffer head and tail pointers
    private int head = 0;
    private int tail = 0;
    private int count = 0;

    public PriceLevel() {
        this.priceTicks = 0L;
        this.totalVolume = 0L;
    }

    // --- Order slot access (single place for the layout arithmetic) ---
    private static int slotOffset(int index) {
        return index * SLOT_WORDS;
    }

    private static int nextIndex(int index) {
        return (index + 1) & MASK; // Fast bitwise modulo
    }

    private long readSlot(int index, int fieldOffset) {
        return this.orderData[slotOffset(index) + fieldOffset];
    }

    private void writeSlot(int index, int fieldOffset, long value) {
        this.orderData[slotOffset(index) + fieldOffset] = value;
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
        writeSlot(tail, OFF_ORDER_ID, orderId);
        writeSlot(tail, OFF_QTY, quantity);
        writeSlot(tail, OFF_CLIENT_ID, clientId);
        tail = nextIndex(tail);
        count++;
        totalVolume += quantity;
        return true;
    }

    /**
     * Reduces quantity at the head of the queue during trade execution/matching.
     */
    public void updateHeadQuantity(long qty) {
        var qty0 = readSlot(head, OFF_QTY);
        writeSlot(head, OFF_QTY, qty);
        totalVolume -= qty0 - qty;
        if (qty == 0) {
            removeHead();
        }
    }

    /**
     * Dequeues the head order when fully matched or cancelled.
     */
    public void removeHead() {
        if (count == 0) return;
        head = nextIndex(head);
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
        return readSlot(head, OFF_ORDER_ID);
    }

    public long peekHeadQuantity() {
        return readSlot(head, OFF_QTY);
    }

    public long peekHeadClientId() {
        return readSlot(head, OFF_CLIENT_ID);
    }
}
