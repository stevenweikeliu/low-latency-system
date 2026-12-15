package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JournalReplayerTest {

    @TempDir
    Path tempDir;

    @Test
    void writesOnlyCsvHeaderWhenJournalHasNoRecords() throws Exception {
        Path journal = tempDir.resolve("empty.bin");
        Files.write(journal, new byte[64]);

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n");
    }

    @Test
    void replaysOrderExecutedRecord() throws Exception {
        Path journal = writeJournal("exec.bin",
                exec(11L, 1_001L, 2_000_200L, 75L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,11,1001,2000200,75,,,\n");
    }

    @Test
    void replaysSelfTradeRejectRecord() throws Exception {
        Path journal = writeJournal("self-trade.bin",
                selfTrade(21L, 5_001L, 5_002L, 900L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "SELF_TRADE_REJECT,21,5001,,,5002,900,\n");
    }

    @Test
    void replaysOrderCancelledRecord() throws Exception {
        Path journal = writeJournal("cancel.bin",
                cancel(31L, 7_001L, 3L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_CANCELLED,31,7001,,,,,3\n");
    }

    @Test
    void replaysOrderNewRecord() throws Exception {
        Path journal = writeJournal("new.bin",
                newOrder(41L, 8_001L, 1_999_800L, 120L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_NEW,41,8001,1999800,120,,,\n");
    }

    @Test
    void replaysMultipleRecordsInFileOrder() throws Exception {
        Path journal = writeJournal("mixed.bin",
                exec(11L, 1_001L, 2_000_200L, 75L),
                cancel(31L, 7_001L, 3L),
                newOrder(41L, 8_001L, 1_999_800L, 120L),
                selfTrade(21L, 5_001L, 5_002L, 900L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,11,1001,2000200,75,,,\n"
                        + "ORDER_CANCELLED,31,7001,,,,,3\n"
                        + "ORDER_NEW,41,8001,1999800,120,,,\n"
                        + "SELF_TRADE_REJECT,21,5001,,,5002,900,\n");
    }

    @Test
    void rejectsUnknownMessageType() throws Exception {
        Path journal = writeJournal("unknown.bin", new Entry(99, new long[]{1L}));

        var out = new StringBuilder();
        assertThatThrownBy(() -> new JournalReplayer(out).replay(journal))
                .isInstanceOf(IOException.class);
    }

    @Test
    void rejectsRecordThatRunsPastEndOfFile() throws Exception {
        Path journal = tempDir.resolve("truncated.bin");
        var bytes = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        bytes.putShort((short) MessageLayout.MSG_TYPE_ORDER_EXECUTED);
        bytes.putShort((short) MessageLayout.EXEC_MSG_LEN);
        bytes.putInt(0); // a record header followed by only 4 payload bytes
        Files.write(journal, bytes.array());

        var out = new StringBuilder();
        assertThatThrownBy(() -> new JournalReplayer(out).replay(journal))
                .isInstanceOf(IOException.class);
    }

    @Test
    void rejectsPayloadLengthThatDoesNotMatchType() throws Exception {
        Path journal = writeJournal("bad-length.bin",
                new Entry(MessageLayout.MSG_TYPE_ORDER_EXECUTED, new long[]{1L, 2L, 3L}));

        var out = new StringBuilder();
        assertThatThrownBy(() -> new JournalReplayer(out).replay(journal))
                .isInstanceOf(IOException.class);
    }

    @Test
    void mainWritesCsvToStdout() throws Exception {
        Path journal = writeJournal("cli.bin", exec(11L, 1_001L, 2_000_200L, 75L));
        var captured = new ByteArrayOutputStream();
        var original = System.out;
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            JournalReplayer.main(new String[]{journal.toString()});
        } finally {
            System.setOut(original);
        }

        assertThat(captured.toString(StandardCharsets.UTF_8))
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,11,1001,2000200,75,,,\n");
    }

    @Test
    void replaysRecordsWrittenByTheProductionTradeLogger() throws Exception {
        Path journal = tempDir.resolve("logger.bin");
        var logger = new ZeroAllocationTradeLogger(Thread::new, journal);
        try {
            logger.logExecution(7L, 1_001L, 2_000_200L, 75L);
            logger.logSelfTradeRejected(8L, 5_001L, 5_002L, 900L);
            logger.logOrderCancelled(9L, 7_001L, 3L);
            logger.logOrderNew(10L, 8_001L, 1_999_800L, 120L);
            logger.drainLogs();
        } finally {
            logger.shutDown();
        }

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,7,1001,2000200,75,,,\n"
                        + "SELF_TRADE_REJECT,8,5001,,,5002,900,\n"
                        + "ORDER_CANCELLED,9,7001,,,,,3\n"
                        + "ORDER_NEW,10,8001,1999800,120,,,\n");
    }

    // --- Fixtures: journals are written through the production writer ---

    private record Entry(int type, long[] fields) {
    }

    private static Entry exec(long seq, long orderId, long priceTicks, long quantity) {
        return new Entry(MessageLayout.MSG_TYPE_ORDER_EXECUTED,
                new long[]{seq, orderId, priceTicks, quantity});
    }

    private static Entry selfTrade(long seq, long incomingOrderId, long restingOrderId, long clientId) {
        return new Entry(MessageLayout.MSG_TYPE_SELF_TRADE_REJECT,
                new long[]{seq, incomingOrderId, restingOrderId, clientId});
    }

    private static Entry cancel(long seq, long orderId, long reasonCode) {
        return new Entry(MessageLayout.MSG_TYPE_ORDER_CANCELLED,
                new long[]{seq, orderId, reasonCode});
    }

    private static Entry newOrder(long seq, long orderId, long priceTicks, long quantity) {
        return new Entry(MessageLayout.MSG_TYPE_ORDER_NEW,
                new long[]{seq, orderId, priceTicks, quantity});
    }

    private Path writeJournal(String name, Entry... entries) throws Exception {
        Path file = tempDir.resolve(name);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(src, file, 4096L)) {
                for (Entry entry : entries) {
                    for (int i = 0; i < entry.fields().length; i++) {
                        src.set(ValueLayout.JAVA_LONG, i * 8L, entry.fields()[i]);
                    }
                    journaler.appendMessage(entry.type(), 0L, entry.fields().length * 8L);
                }
            }
        }
        return file;
    }
}
