package com.vampireteeth.trading;

public class MessageLayout {

    // Record Layout Offsets (64 Bytes per Record)
    private static final long MAX_RECORD_SIZE          = 64L;

    // --- Message Type Identifiers ---
    public static final int MSG_TYPE_ORDER_EXECUTED    = 1;
    public static final int MSG_TYPE_SELF_TRADE_REJECT  = 2;
    public static final int MSG_TYPE_ORDER_CANCELLED    = 3;
    public static final int MSG_TYPE_ORDER_NEW    = 4;
    public static final int MSG_TYPE_ORDER_MODIFIED = 5;

    // Type 1: Order Executed (32 bytes)
    public static final int EXEC_OFFSET_TIMESTAMP = 0;   // long (8 bytes)
    public static final int EXEC_OFFSET_ORDER_ID  = 8;   // long (8 bytes)
    public static final int EXEC_OFFSET_PRICE     = 16;  // long (8 bytes)
    public static final int EXEC_OFFSET_QUANTITY  = 24;  // long  (8 bytes)
    public static final int EXEC_MSG_LEN          = 32;

    // Type 2: Self-Trade Rejected (32 bytes)
    public static final int STR_OFFSET_TIMESTAMP  = 0;   // long (8 bytes)
    public static final int STR_OFFSET_INCOMING_ID = 8;   // long (8 bytes)
    public static final int STR_OFFSET_RESTING_ID  = 16;  // long (8 bytes)
    public static final int STR_OFFSET_CLIENT_ID   = 24;  // long  (8 bytes)
    public static final int STR_MSG_LEN           = 32;
    // Type 3: Order Cancelled (24 bytes)
    public static final int CANCEL_OFFSET_TIMESTAMP = 0;  // long (8 bytes)
    public static final int CANCEL_OFFSET_ORDER_ID  = 8;  // long (8 bytes)
    public static final int CANCEL_OFFSET_REASON    = 16; // long (8 bytes)
    public static final int CANCEL_MSG_LEN          = 24;
    // Type 4: New Order (32 bytes)
    public static final int NEW_OFFSET_TIMESTAMP = 0; // long (8 bytes)
    public static final int NEW_OFFSET_ORDER_ID = 8; // long (8 bytes)
    public static final int NEW_OFFSET_PRICE     = 16;  // long (8 bytes)
    public static final int NEW_OFFSET_QUANTITY  = 24;  // long  (8 bytes)
    public static final int NEW_MSG_LEN          = 32;
    // Type 5: Order Modified (32 bytes)
    public static final int MODIFIED_OFFSET_TIMESTAMP = 0; // long (8 bytes)
    public static final int MODIFIED_OFFSET_ORDER_ID = 8;  // long (8 bytes)
    public static final int MODIFIED_OFFSET_PRICE     = 16; // long (8 bytes)
    public static final int MODIFIED_OFFSET_QUANTITY  = 24; // long (8 bytes)
    public static final int MODIFIED_MSG_LEN          = 32;
}
