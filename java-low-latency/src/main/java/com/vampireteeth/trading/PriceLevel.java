package com.vampireteeth.trading;

/**
 * High-performance, zero-allocation PriceLevel tracking orders at a single price point.
 * Extends {@link OrderList} so the intrusive order storage lives directly in the level
 * object, avoiding a separate {@code OrderList} reference on every access.
 */
public class PriceLevel extends OrderList {

    private long priceTicks;

    public PriceLevel() {
        this.priceTicks = 0L;
    }

    /**
     * Resets state for pool reusability without triggering GC allocations.
     */
    public void reset(long priceTicks) {
        this.priceTicks = priceTicks;
        super.reset();
    }

    void setPriceTicks(long priceTicks) {
        this.priceTicks = priceTicks;
    }

    /**
     * Appends a new limit order to the tail of the price level (FIFO).
     */
    public boolean addOrder(long orderId, long quantity, long clientId) {
        return addOrderSlot(orderId, quantity, clientId) != -1;
    }

    /**
     * Appends a new order and returns its preallocated slot, or {@code -1} when full.
     */
    int addOrderSlot(long orderId, long quantity, long clientId) {
        return add(orderId, quantity, clientId);
    }

    /**
     * Reduces quantity at the head of the queue during trade execution/matching.
     */
    public void updateHeadQuantity(long qty) {
        int headSlot = head();
        if (qty == 0) {
            remove(headSlot);
        } else {
            updateQuantity(headSlot, qty);
        }
    }

    /**
     * Dequeues the head order when fully matched or cancelled.
     */
    public void removeHead() {
        if (isEmpty()) {
            return;
        }
        remove(head());
    }

    // --- Package-private slot operations for cancel/modify ---
    long removeSlot(int slot) {
        return remove(slot);
    }

    long orderIdAt(int slot) {
        return orderId(slot);
    }

    long quantityAt(int slot) {
        return quantity(slot);
    }

    long clientIdAt(int slot) {
        return clientId(slot);
    }

    // --- High-Speed Getters & Lookups (< 1 ns) ---
    public long getPriceTicks() {
        return priceTicks;
    }

    public long getTotalVolume() {
        return totalVolume();
    }

    @Override
    public boolean isEmpty() {
        return super.isEmpty();
    }

    public int getOrderCount() {
        return size();
    }

    @Override
    public long peekHeadOrderId() {
        return super.peekHeadOrderId();
    }

    @Override
    public long peekHeadQuantity() {
        return super.peekHeadQuantity();
    }

    @Override
    public long peekHeadClientId() {
        return super.peekHeadClientId();
    }
}
