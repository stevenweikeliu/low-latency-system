package com.vampireteeth.trading;

/**
 * Named order type values used by ingress events and the matcher.
 */
public final class OrderType {

    public static final int LIMIT = 0;
    public static final int MARKET = 1;

    private OrderType() {
    }
}
