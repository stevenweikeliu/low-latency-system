package com.vampireteeth.trading;

import org.agrona.collections.Int2ObjectHashMap;

import java.util.function.LongFunction;

/** Registry of order books keyed by symbol id. Owned by the matching thread once started. */
final class OrderBooks {

    private final Int2ObjectHashMap<OrderBook> books = new Int2ObjectHashMap<>();
    private final LongFunction<OrderBook> factory;

    OrderBooks(LongFunction<OrderBook> factory) {
        this.factory = factory;
    }

    /**
     * Returns the book for {@code symbolId}, creating it on first use. Repeated calls for an
     * existing symbol leave the original book untouched and ignore {@code minPriceTick}.
     */
    OrderBook setUp(int symbolId, long minPriceTick) {
        OrderBook existing = books.get(symbolId);
        if (existing != null) {
            return existing;
        }
        OrderBook created = factory.apply(minPriceTick);
        books.put(symbolId, created);
        return created;
    }

    OrderBook get(int symbolId) {
        return books.get(symbolId);
    }
}
