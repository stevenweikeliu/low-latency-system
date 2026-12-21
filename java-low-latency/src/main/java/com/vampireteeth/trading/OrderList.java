package com.vampireteeth.trading;

/**
 * Fixed-capacity intrusive doubly linked list of resting orders.
 *
 * <p>Slots live in a heap {@code long[]} with four words per slot: order id, quantity,
 * client id, and packed links (high 32 bits previous slot, low 32 bits next slot;
 * {@code -1} is null). Removed slots are pushed onto a singly linked free list using
 * the low 32 bits of the slot's link word. Allocation reuses free slots before
 * consuming never-used slots, so add, remove and move-to-tail are all O(1).
 *
 * <p>Not thread-safe; owned by the matching thread.
 */
class OrderList {

    static final int CAPACITY = 1 << 9; // 512

    private static final int SLOT_WORDS = 4;
    private static final int OFF_ORDER_ID = 0;
    private static final int OFF_QTY = 1;
    private static final int OFF_CLIENT_ID = 2;
    private static final int OFF_LINKS = 3;
    private static final int NIL = -1;

    private final long[] orderData = new long[CAPACITY * SLOT_WORDS];

    private int head = NIL;
    private int tail = NIL;
    private int freeHead = NIL;
    private int nextUnused = 0;
    private int count = 0;
    private long totalVolume = 0L;

    private static int slotOffset(int slot) {
        return slot << 2;
    }

    private long links(int slot) {
        return orderData[slotOffset(slot) + OFF_LINKS];
    }

    private int prevOf(int slot) {
        return (int) (links(slot) >> 32);
    }

    private int nextOf(int slot) {
        return (int) links(slot);
    }

    private void writeLinks(int slot, int prev, int next) {
        orderData[slotOffset(slot) + OFF_LINKS] =
                ((long) prev << 32) | (next & 0xFFFF_FFFFL);
    }

    private void writePrev(int slot, int prev) {
        int offset = slotOffset(slot) + OFF_LINKS;
        orderData[offset] = ((long) prev << 32) | (orderData[offset] & 0xFFFF_FFFFL);
    }

    private void writeNext(int slot, int next) {
        int offset = slotOffset(slot) + OFF_LINKS;
        orderData[offset] = (orderData[offset] & 0xFFFF_FFFF_0000_0000L)
                | (next & 0xFFFF_FFFFL);
    }

    private int allocateSlot() {
        if (freeHead != NIL) {
            int slot = freeHead;
            freeHead = nextOf(slot);
            return slot;
        }
        if (nextUnused < CAPACITY) {
            return nextUnused++;
        }
        return NIL;
    }

    /**
     * Appends an order to the tail.
     *
     * @return the allocated slot, or {@code -1} when the list is full
     */
    final int add(long orderId, long quantity, long clientId) {
        int slot = allocateSlot();
        if (slot == NIL) {
            return NIL;
        }
        int offset = slotOffset(slot);
        orderData[offset + OFF_ORDER_ID] = orderId;
        orderData[offset + OFF_QTY] = quantity;
        orderData[offset + OFF_CLIENT_ID] = clientId;
        writeLinks(slot, tail, NIL);
        if (tail != NIL) {
            writeNext(tail, slot);
        } else {
            head = slot;
        }
        tail = slot;
        count++;
        totalVolume += quantity;
        return slot;
    }

    /**
     * Unlinks an active slot and pushes it onto the free list.
     *
     * @return the removed order id
     */
    final long remove(int slot) {
        int offset = slotOffset(slot);
        long orderId = orderData[offset + OFF_ORDER_ID];
        long quantity = orderData[offset + OFF_QTY];
        int prev = prevOf(slot);
        int next = nextOf(slot);
        if (prev != NIL) {
            writeNext(prev, next);
        } else {
            head = next;
        }
        if (next != NIL) {
            writePrev(next, prev);
        } else {
            tail = prev;
        }
        count--;
        totalVolume -= quantity;
        writeLinks(slot, NIL, freeHead);
        freeHead = slot;
        return orderId;
    }

    /**
     * Updates the quantity of an active slot and adjusts total volume.
     */
    final void updateQuantity(int slot, long newQuantity) {
        int offset = slotOffset(slot) + OFF_QTY;
        long oldQuantity = orderData[offset];
        orderData[offset] = newQuantity;
        totalVolume += newQuantity - oldQuantity;
    }

    /**
     * Unlinks an active slot and re-appends it to the tail without freeing it.
     * No-op when the slot is already the tail (including the only order).
     */
    final void moveToTail(int slot) {
        if (slot == tail) {
            return;
        }
        int prev = prevOf(slot);
        int next = nextOf(slot);
        if (prev != NIL) {
            writeNext(prev, next);
        } else {
            head = next;
        }
        writePrev(next, prev);
        writeLinks(slot, tail, NIL);
        writeNext(tail, slot);
        tail = slot;
    }

    final int head() {
        return head;
    }

    final int tail() {
        return tail;
    }

    final int size() {
        return count;
    }

    boolean isEmpty() {
        return count == 0;
    }

    final long totalVolume() {
        return totalVolume;
    }

    final long orderId(int slot) {
        return orderData[slotOffset(slot) + OFF_ORDER_ID];
    }

    final long quantity(int slot) {
        return orderData[slotOffset(slot) + OFF_QTY];
    }

    final long clientId(int slot) {
        return orderData[slotOffset(slot) + OFF_CLIENT_ID];
    }

    long peekHeadOrderId() {
        return orderData[slotOffset(head) + OFF_ORDER_ID];
    }

    long peekHeadQuantity() {
        return orderData[slotOffset(head) + OFF_QTY];
    }

    long peekHeadClientId() {
        return orderData[slotOffset(head) + OFF_CLIENT_ID];
    }

    /**
     * Clears the list in O(1). Stale slot contents are ignored and overwritten on
     * allocation; all 512 slots become available again.
     */
    final void reset() {
        head = NIL;
        tail = NIL;
        freeHead = NIL;
        nextUnused = 0;
        count = 0;
        totalVolume = 0L;
    }
}
