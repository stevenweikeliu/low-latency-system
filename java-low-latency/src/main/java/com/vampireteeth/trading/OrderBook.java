package com.vampireteeth.trading;

public interface OrderBook {
    String MSG_PRICE_LEVEL_POOL_FULL = "Rejection from order book: Price Level Pool is Full!";
    String MSG_BID_PRICE_ARRAY_FULL = "Rejection from order book: Bid Price Array is Full!";
    String MSG_ASK_PRICE_ARRAY_FULL = "Rejection from order book: Ask Price Array is Full!";

    IllegalStateException PRICE_LEVEL_POOL_FULL =
            StacklessExceptions.illegalState(MSG_PRICE_LEVEL_POOL_FULL);

    IllegalStateException BID_PRICE_ARRAY_FULL =
            StacklessExceptions.illegalState(MSG_BID_PRICE_ARRAY_FULL);

    IllegalStateException ASK_PRICE_ARRAY_FULL =
            StacklessExceptions.illegalState(MSG_ASK_PRICE_ARRAY_FULL);

    // Price helper: 199.98 → 1_999_800 ticks (4 dp)
    static long ticks(double price) {
        return Math.round(price * 10_000);
    }

    long bestBid();

    long bestAsk();

    PriceLevel bestBidLevel();

    PriceLevel bestAskLevel();

    /**
     * Adds a resting order to the book and indexes it by {@code orderId}.
     *
     * @return {@code true} when the order was inserted, {@code false} when the order id is
     *         already active or its price level is full
     */
    boolean insertNewOrder(long orderId, long clientId, long price, long remaining, long seq, int side);

    long bestAskClientId();

    long bestAskOrderId();

    long bestAskOrderQuantity();

    long bestAskPriceTicks();

    long bestBidClientId();

    long bestBidOrderId();

    long bestBidOrderQuantity();

    long bestBidPriceTicks();

    void updateBestAsk(long quantity);

    void updateBestBid(long quantity);

    boolean priceRangeCheck(long price, int side);

    /**
     * Looks up a resting order by its unique id within this symbol book.
     *
     * @return an opaque, non-negative packed location to pass to the order accessors/modifiers
     *         below, or {@code -1} when no active order with this id is indexed
     */
    long findOrder(long orderId);

    /**
     * Returns the limit price (ticks) of the resting order at {@code location}.
     */
    long orderPrice(long location);

    /**
     * Returns the side ({@link Side#BUY} or {@link Side#SELL}) of the resting order at
     * {@code location}.
     */
    int orderSide(long location);

    /**
     * Returns the remaining quantity of the resting order at {@code location}.
     */
    long orderQuantity(long location);

    /**
     * Updates the stored remaining quantity of the resting order at {@code location}, keeping
     * its time priority and index entry unchanged.
     */
    void updateOrderQuantity(long location, long newQuantity);

    /**
     * Relinks the resting order at {@code location} to the tail of its price level without
     * changing its location, quantity, or index entry.
     */
    void moveOrderToTail(long location);

    /**
     * Removes a resting order from its price level and from the order index in O(1).
     *
     * @return {@code true} when the order was present and removed, {@code false} when unknown
     */
    boolean cancelOrder(long orderId);

    /**
     * Removes a resting order using a location previously returned by {@link #findOrder(long)}.
     * The removal is applied only when the index still maps {@code orderId} to {@code location},
     * so a stale location cannot remove a newer order that reused the slot.
     *
     * @return {@code true} when the order was present at that location and removed,
     *         {@code false} otherwise
     */
    boolean cancelOrderAt(long orderId, long location);
}
