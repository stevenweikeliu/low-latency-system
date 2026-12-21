package com.vampireteeth.trading;

/**
 * Named order action values used by ingress events and the matcher.
 */
public final class OrderAction {

    public static final int NEW = 0;
    public static final int CANCEL = 1;
    public static final int MODIFY = 2;

    private OrderAction() {
    }
}
