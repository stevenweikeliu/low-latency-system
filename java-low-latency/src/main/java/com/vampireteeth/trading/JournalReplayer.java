package com.vampireteeth.trading;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public final class JournalReplayer {

    static final String CSV_HEADER = "type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode";

    private static final int HEADER_SIZE = 4;
    private static final long ALIGNMENT = 8L;
    private static final String EMPTY = "";

    private final Appendable out;

    public JournalReplayer(Appendable out) {
        this.out = out;
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("Usage: JournalReplayer <journal-file>");
            System.exit(2);
            return;
        }
        new JournalReplayer(System.out).replay(Path.of(args[0]));
    }

    public void replay(Path journal) throws IOException {
        out.append(CSV_HEADER).append('\n');

        try (FileChannel channel = FileChannel.open(journal, StandardOpenOption.READ);
             Arena arena = Arena.ofConfined()) {
            long size = channel.size();
            if (size < HEADER_SIZE) {
                return;
            }
            MemorySegment segment = channel.map(FileChannel.MapMode.READ_ONLY, 0L, size, arena);

            long offset = 0L;
            while (offset + HEADER_SIZE <= size) {
                short type = segment.get(ValueLayout.JAVA_SHORT_UNALIGNED, offset);
                short length = segment.get(ValueLayout.JAVA_SHORT_UNALIGNED, offset + 2L);
                if (type == 0 && length == 0) {
                    break; // zero-filled tail of the pre-allocated file
                }

                int expectedLength = switch (type) {
                    case MessageLayout.MSG_TYPE_ORDER_EXECUTED -> MessageLayout.EXEC_MSG_LEN;
                    case MessageLayout.MSG_TYPE_SELF_TRADE_REJECT -> MessageLayout.STR_MSG_LEN;
                    case MessageLayout.MSG_TYPE_ORDER_CANCELLED -> MessageLayout.CANCEL_MSG_LEN;
                    case MessageLayout.MSG_TYPE_ORDER_NEW -> MessageLayout.NEW_MSG_LEN;
                    default -> throw new IOException(
                            "Unknown message type " + type + " at offset " + offset);
                };
                if (length != expectedLength) {
                    throw new IOException("Message type " + type + " at offset " + offset
                            + " has payload length " + length + ", expected " + expectedLength);
                }

                long recordSize = alignedSize(length);
                if (offset + recordSize > size) {
                    throw new IOException("Record at offset " + offset + " needs " + recordSize
                            + " bytes but the journal is " + size + " bytes");
                }

                long payload = offset + HEADER_SIZE;
                switch (type) {
                    case MessageLayout.MSG_TYPE_ORDER_EXECUTED -> row("ORDER_EXECUTED",
                            num(getLong(segment, payload + MessageLayout.EXEC_OFFSET_TIMESTAMP)),
                            num(getLong(segment, payload + MessageLayout.EXEC_OFFSET_ORDER_ID)),
                            num(getLong(segment, payload + MessageLayout.EXEC_OFFSET_PRICE)),
                            num(getLong(segment, payload + MessageLayout.EXEC_OFFSET_QUANTITY)),
                            EMPTY, EMPTY, EMPTY);
                    case MessageLayout.MSG_TYPE_SELF_TRADE_REJECT -> row("SELF_TRADE_REJECT",
                            num(getLong(segment, payload + MessageLayout.STR_OFFSET_TIMESTAMP)),
                            num(getLong(segment, payload + MessageLayout.STR_OFFSET_INCOMING_ID)),
                            EMPTY, EMPTY,
                            num(getLong(segment, payload + MessageLayout.STR_OFFSET_RESTING_ID)),
                            num(getLong(segment, payload + MessageLayout.STR_OFFSET_CLIENT_ID)),
                            EMPTY);
                    case MessageLayout.MSG_TYPE_ORDER_CANCELLED -> row("ORDER_CANCELLED",
                            num(getLong(segment, payload + MessageLayout.CANCEL_OFFSET_TIMESTAMP)),
                            num(getLong(segment, payload + MessageLayout.CANCEL_OFFSET_ORDER_ID)),
                            EMPTY, EMPTY, EMPTY, EMPTY,
                            num(getLong(segment, payload + MessageLayout.CANCEL_OFFSET_REASON)));
                    case MessageLayout.MSG_TYPE_ORDER_NEW -> row("ORDER_NEW",
                            num(getLong(segment, payload + MessageLayout.NEW_OFFSET_TIMESTAMP)),
                            num(getLong(segment, payload + MessageLayout.NEW_OFFSET_ORDER_ID)),
                            num(getLong(segment, payload + MessageLayout.NEW_OFFSET_PRICE)),
                            num(getLong(segment, payload + MessageLayout.NEW_OFFSET_QUANTITY)),
                            EMPTY, EMPTY, EMPTY);
                    default -> throw new IOException(
                            "Unknown message type " + type + " at offset " + offset);
                }

                offset += recordSize;
            }
        }
    }

    private static long getLong(MemorySegment segment, long offset) {
        return segment.get(ValueLayout.JAVA_LONG_UNALIGNED, offset);
    }

    private static String num(long value) {
        return Long.toString(value);
    }

    private void row(String type, String seq, String orderId, String priceTicks, String quantity,
                     String restingOrderId, String clientId, String reasonCode) throws IOException {
        out.append(type).append(',')
                .append(seq).append(',')
                .append(orderId).append(',')
                .append(priceTicks).append(',')
                .append(quantity).append(',')
                .append(restingOrderId).append(',')
                .append(clientId).append(',')
                .append(reasonCode).append('\n');
    }

    private static long alignedSize(long payloadLength) {
        return (HEADER_SIZE + payloadLength + ALIGNMENT - 1) & ~(ALIGNMENT - 1);
    }
}
