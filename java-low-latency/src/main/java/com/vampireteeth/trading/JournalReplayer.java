package com.vampireteeth.trading;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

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
            System.err.println("Usage: JournalReplayer <journal-file-or-directory>");
            System.exit(2);
            return;
        }
        new JournalReplayer(System.out).replayAll(Path.of(args[0]));
    }

    /**
     * Replays one journal file.
     */
    public void replay(Path journal) throws IOException {
        out.append(CSV_HEADER).append('\n');
        replayFile(journal);
    }

    /**
     * Replays a whole roll: every file whose name is the base name or {@code base.<n>}, in
     * generation order. A directory argument replays every file in it in the same order.
     */
    public void replayAll(Path baseOrDirectory) throws IOException {
        out.append(CSV_HEADER).append('\n');
        for (Path file : rollFiles(baseOrDirectory)) {
            replayFile(file);
        }
    }

    private static List<Path> rollFiles(Path baseOrDirectory) throws IOException {
        if (Files.isDirectory(baseOrDirectory)) {
            List<Path> files = filesInGenerationOrder(baseOrDirectory);
            requireNotEmpty(files, baseOrDirectory);
            return files;
        }

        // Scan the directory instead of stopping at the first missing generation: a deleted
        // generation must not hide the ones after it.
        List<Path> files = new ArrayList<>();
        Path parent = baseOrDirectory.toAbsolutePath().getParent();
        String baseName = baseOrDirectory.getFileName().toString();
        if (parent != null && Files.isDirectory(parent)) {
            try (Stream<Path> listing = Files.list(parent)) {
                listing.filter(Files::isRegularFile)
                        .filter(file -> rollBaseName(file.getFileName().toString()).equals(baseName))
                        .forEach(files::add);
            }
        }
        files.sort(Comparator.comparingInt(
                file -> generationOf(file.getFileName().toString())));
        requireNotEmpty(files, baseOrDirectory);
        return files;
    }

    private static void requireNotEmpty(List<Path> files, Path path) throws IOException {
        if (files.isEmpty()) {
            throw new IOException("No journal files found at " + path);
        }
    }

    private static List<Path> filesInGenerationOrder(Path directory) throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> listing = Files.list(directory)) {
            listing.filter(Files::isRegularFile)
                    .filter(file -> looksLikeJournal(file.getFileName().toString()))
                    .forEach(files::add);
        }
        files.sort(Comparator
                .comparing((Path file) -> rollBaseName(file.getFileName().toString()))
                .thenComparingInt(file -> generationOf(file.getFileName().toString())));
        return files;
    }

    /**
     * Directory replay only picks up journal files: {@code *.bin} or a rolled {@code <name>.<n>}.
     * Anything else (CSV dumps, notes) is left alone.
     */
    private static boolean looksLikeJournal(String fileName) {
        return fileName.endsWith(".bin")
                || (fileName.lastIndexOf('.') > 0
                    && isDigits(fileName.substring(fileName.lastIndexOf('.') + 1)));
    }

    private static String rollBaseName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && isDigits(fileName.substring(dot + 1))) {
            return fileName.substring(0, dot);
        }
        return fileName;
    }

    private static int generationOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            String suffix = fileName.substring(dot + 1);
            if (isDigits(suffix)) {
                try {
                    return Integer.parseInt(suffix);
                } catch (NumberFormatException e) {
                    return Integer.MAX_VALUE;
                }
            }
        }
        return 0;
    }

    private static boolean isDigits(String value) {
        if (value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private void replayFile(Path journal) throws IOException {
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
                    case MessageLayout.MSG_TYPE_ORDER_MODIFIED -> MessageLayout.MODIFIED_MSG_LEN;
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
                    case MessageLayout.MSG_TYPE_ORDER_MODIFIED -> row("ORDER_MODIFIED",
                            num(getLong(segment, payload + MessageLayout.MODIFIED_OFFSET_TIMESTAMP)),
                            num(getLong(segment, payload + MessageLayout.MODIFIED_OFFSET_ORDER_ID)),
                            num(getLong(segment, payload + MessageLayout.MODIFIED_OFFSET_PRICE)),
                            num(getLong(segment, payload + MessageLayout.MODIFIED_OFFSET_QUANTITY)),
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
