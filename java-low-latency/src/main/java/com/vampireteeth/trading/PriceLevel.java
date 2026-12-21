package com.vampireteeth.trading;

/**
 * High-performance, zero-allocation PriceLevel tracking orders at a single price point.
 * Delegates FIFO order storage to {@link OrderList}, an intrusive doubly linked list over
 * fixed heap primitive slots.
 */
public class PriceLevel {

    private long priceTicks;
    private final OrderList orders = new OrderList();

    public PriceLevel() {
        this.priceTicks = 0L;
    }

    /**
     * Resets state for pool reusability without triggering GC allocations.
     */
    public void reset(long priceTicks) {
        this.priceTicks = priceTicks;
        orders.reset();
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
        return orders.add(orderId, quantity, clientId);
    }

    /**
     * Reduces quantity at the head of the queue during trade execution/matching.
     */
    public void updateHeadQuantity(long qty) {
        int head = orders.head();
        if (qty == 0) {
            orders.remove(head);
        } else {
            orders.updateQuantity(head, qty);
        }
    }

    /**
     * Dequeues the head order when fully matched or cancelled.
     */
    public void removeHead() {
        if (orders.isEmpty()) {
            return;
        }
        orders.remove(orders.head());
    }

    // --- Package-private slot operations for cancel/modify ---
    long removeSlot(int slot) {
        return orders.remove(slot);
    }

    void updateQuantity(int slot, long newQuantity) {
        orders.updateQuantity(slot, newQuantity);
    }

    void moveToTail(int slot) {
        orders.moveToTail(slot);
    }

    long orderIdAt(int slot) {
        return orders.orderId(slot);
    }

    long quantityAt(int slot) {
        return orders.quantity(slot);
    }

    long clientIdAt(int slot) {
        return orders.clientId(slot);
    }

    // --- High-Speed Getters & Lookups (< 1 ns) ---
    public long getPriceTicks() {
        return priceTicks;
    }

    public long getTotalVolume() {
        return orders.totalVolume();
    }

    public boolean isEmpty() {
        return orders.isEmpty();
    }

    public int getOrderCount() {
        return orders.size();
    }

    public long peekHeadOrderId() {
        return orders.peekHeadOrderId();
    }

    public long peekHeadQuantity() {
        return orders.peekHeadQuantity();
    }

    public long peekHeadClientId() {
        return orders.peekHeadClientId();
    }
}
