package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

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
    void replaysMarketUnfilledCancellationReason() throws Exception {
        Path journal = writeJournal("market-cancel.bin", cancel(33L, 7_003L, 8L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_CANCELLED,33,7003,,,,,8\n");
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
    void replaysOrderModifiedRecord() throws Exception {
        Path journal = writeJournal("modified.bin",
                modified(51L, 9_001L, 2_000_200L, 60L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_MODIFIED,51,9001,2000200,60,,,\n");
    }

    @Test
    void replaysMultipleRecordsInFileOrder() throws Exception {
        Path journal = writeJournal("mixed.bin",
                exec(11L, 1_001L, 2_000_200L, 75L),
                cancel(31L, 7_001L, 3L),
                newOrder(41L, 8_001L, 1_999_800L, 120L),
                modified(51L, 9_001L, 2_000_200L, 60L),
                selfTrade(21L, 5_001L, 5_002L, 900L));

        var out = new StringBuilder();
        new JournalReplayer(out).replay(journal);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,11,1001,2000200,75,,,\n"
                        + "ORDER_CANCELLED,31,7001,,,,,3\n"
                        + "ORDER_NEW,41,8001,1999800,120,,,\n"
                        + "ORDER_MODIFIED,51,9001,2000200,60,,,\n"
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
        var journaler = new MemoryMappedFileJournaler(tempDir, "logger.bin", 4096L);
        var logger = new ZeroAllocationTradeLogger(Thread::new, journaler);
        try {
            logger.logExecution(7L, 1_001L, 2_000_200L, 75L);
            logger.logSelfTradeRejected(8L, 5_001L, 5_002L, 900L);
            logger.logOrderCancelled(9L, 7_001L, 3L);
            logger.logOrderNew(10L, 8_001L, 1_999_800L, 120L);
            logger.logOrderModified(11L, 9_001L, 2_000_200L, 60L);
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
                        + "ORDER_NEW,10,8001,1999800,120,,,\n"
                        + "ORDER_MODIFIED,11,9001,2000200,60,,,\n");
    }

    @Test
    void writesIntoTheConfiguredDirectoryAndFilePrefix() throws Exception {
        Path logDirectory = tempDir.resolve("logs");
        Files.createDirectories(logDirectory);

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler =
                         new MemoryMappedFileJournaler(logDirectory, "engine-a.bin", 80L)) {
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));
                append(journaler, src, exec(3L, 103L, 1_000_300L, 3L));
            }
        }

        assertThat(logDirectory.resolve("engine-a.bin")).exists();
        assertThat(logDirectory.resolve("engine-a.bin.1")).exists();

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(logDirectory.resolve("engine-a.bin"));
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n");
    }

    @Test
    void rejectsAJournalFileThatCannotHoldOneRecord() {
        assertThatThrownBy(() -> new MemoryMappedFileJournaler(tempDir.resolve("small.bin"), 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Journal file must hold at least one record")
                .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
    }

    @Test
    void rejectsAMissingJournalDirectory() {
        Path missing = tempDir.resolve("missing");

        assertThatThrownBy(() -> new MemoryMappedFileJournaler(missing, "engine-a.bin", 4096L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Journal directory does not exist")
                .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
    }

    @Test
    void rejectsABlankJournalFilePrefix() {
        assertThatThrownBy(() -> new MemoryMappedFileJournaler(tempDir, " ", 4096L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Journal file prefix must not be blank")
                .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
    }

    @Test
    void rejectsAJournalFilePrefixContainingAPath() {
        assertThatThrownBy(() -> new MemoryMappedFileJournaler(tempDir, "nested/engine-a.bin", 4096L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Journal file prefix must be a file name")
                .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
    }

    @Test
    void rollsIntoANewFileWhenTheCurrentFileIsFull() throws Exception {
        // Capacity 80 holds two 40-byte ORDER_EXECUTED records; the third rolls to roll.bin.1.
        Path base = tempDir.resolve("roll.bin");
        appendEntries(base, 80L,
                exec(1L, 101L, 1_000_100L, 1L),
                exec(2L, 102L, 1_000_200L, 2L),
                exec(3L, 103L, 1_000_300L, 3L));

        Path rolled = tempDir.resolve("roll.bin.1");
        assertThat(base).exists();
        assertThat(rolled).exists();

        var first = new StringBuilder();
        new JournalReplayer(first).replay(base);
        assertThat(first.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n");

        var second = new StringBuilder();
        new JournalReplayer(second).replay(rolled);
        assertThat(second.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n");
    }

    @Test
    void replaysTheWholeRollInGenerationOrder() throws Exception {
        Path base = tempDir.resolve("whole-roll.bin");
        appendEntries(base, 80L,
                exec(1L, 101L, 1_000_100L, 1L),
                exec(2L, 102L, 1_000_200L, 2L),
                exec(3L, 103L, 1_000_300L, 3L));

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n");
    }

    @Test
    void startsANewFileOnEveryOpenWithoutOverwritingThePreviousRun() throws Exception {
        Path base = tempDir.resolve("runs.bin");
        appendEntries(base, 4096L, newOrder(1L, 101L, 1_999_800L, 10L));
        appendEntries(base, 4096L, newOrder(2L, 102L, 2_000_200L, 20L));

        assertThat(tempDir.resolve("runs.bin.1")).exists();

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_NEW,1,101,1999800,10,,,\n"
                        + "ORDER_NEW,2,102,2000200,20,,,\n");
    }

    @Test
    void ordersRolledFilesNumericallyRatherThanLexically() throws Exception {
        Path base = tempDir.resolve("many.bin");
        for (int i = 1; i <= 11; i++) {
            appendEntries(base, 4096L, newOrder(i, 1_000L + i, 1_999_800L, 10L));
        }
        assertThat(tempDir.resolve("many.bin.10")).exists();

        var expected = new StringBuilder(
                "type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n");
        for (int i = 1; i <= 11; i++) {
            expected.append("ORDER_NEW,").append(i).append(',')
                    .append(1_000L + i).append(",1999800,10,,,\n");
        }

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(tempDir); // directory: baseName + numeric generation sort
        assertThat(out.toString()).isEqualTo(expected.toString());
    }

    @Test
    void ignoresUnrelatedFilesWhenReplayingADirectory() throws Exception {
        appendEntries(tempDir.resolve("roll.bin"), 4096L,
                newOrder(1L, 101L, 1_999_800L, 10L),
                newOrder(2L, 102L, 2_000_200L, 20L));
        Files.writeString(tempDir.resolve("trading-journal.csv"), "not a journal");
        Files.writeString(tempDir.resolve("README.txt"), "notes");

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(tempDir);

        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_NEW,1,101,1999800,10,,,\n"
                        + "ORDER_NEW,2,102,2000200,20,,,\n");
    }

    @Test
    void rejectsAMissingJournalPath() {
        var out = new StringBuilder();
        assertThatThrownBy(() -> new JournalReplayer(out).replayAll(tempDir.resolve("does-not-exist.bin")))
                .isInstanceOf(IOException.class);
    }

    @Test
    void preparesTheNextFileOnStart() throws Exception {
        Path base = tempDir.resolve("prep.bin");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 4096L)) {
                awaitExists(tempDir.resolve("prep.bin.1"));
                assertThat(tempDir.resolve("prep.bin.2")).doesNotExist();
            }
        }
    }

    @Test
    void closeStopsTheRotator() throws Exception {
        Path base = tempDir.resolve("closing.bin");
        var threads = new CopyOnWriteArrayList<Thread>();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "test-rotator");
            thread.setDaemon(true);
            threads.add(thread);
            return thread;
        };

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler =
                         new MemoryMappedFileJournaler(base, 80L, factory)) {
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));
                append(journaler, src, exec(3L, 103L, 1_000_300L, 3L)); // forces a rotation
            }
        }

        assertThat(threads).hasSize(1).allMatch(thread -> !thread.isAlive());
        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n");
    }

    @Test
    @Timeout(5)
    void backpressuresWhenTheNextFileIsNotReadyYet() throws Exception {
        Path base = tempDir.resolve("slow-next.bin");
        ThreadFactory slowFactory = runnable -> {
            Thread thread = new Thread(() -> {
                try {
                    Thread.sleep(300); // hold B back while the appender fills A
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                runnable.run();
            }, "slow-rotator");
            thread.setDaemon(true);
            return thread;
        };

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler =
                         new MemoryMappedFileJournaler(base, 80L, slowFactory)) {
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));
                append(journaler, src, exec(3L, 103L, 1_000_300L, 3L)); // must park, not fail
            }
        }

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n");
    }

    @Test
    void writesAcrossMultipleSwapsWhileTheRotatorCatchesUp() throws Exception {
        Path base = tempDir.resolve("many-swaps.bin");
        appendEntries(base, 80L,
                exec(1L, 101L, 1_000_100L, 1L),
                exec(2L, 102L, 1_000_200L, 2L),
                exec(3L, 103L, 1_000_300L, 3L),
                exec(4L, 104L, 1_000_400L, 4L),
                exec(5L, 105L, 1_000_500L, 5L));

        assertThat(tempDir.resolve("many-swaps.bin.2")).exists();

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n"
                        + "ORDER_EXECUTED,4,104,1000400,4,,,\n"
                        + "ORDER_EXECUTED,5,105,1000500,5,,,\n");
    }

    @Test
    void doesNotSwapWhenTheLastRecordFitsExactly() throws Exception {
        Path base = tempDir.resolve("exact.bin");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 80L)) {
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));

                // A premature swap would reset the offset to 40; the file is exactly full here.
                assertThat(journaler.getWriteOffset()).isEqualTo(80L);
            }
        }

        assertThat(tempDir.resolve("exact.bin.2")).doesNotExist();

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n");
    }

    @Test
    @Timeout(5)
    void beginCloseWakesAnAppenderWaitingForTheNextFile() throws Exception {
        Path base = tempDir.resolve("closing-while-spinning.bin");
        ThreadFactory slowFactory = runnable -> {
            Thread thread = new Thread(() -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                runnable.run();
            }, "slow-rotator");
            thread.setDaemon(true);
            return thread;
        };

        try (Arena arena = Arena.ofShared()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler =
                         new MemoryMappedFileJournaler(base, 80L, slowFactory)) {
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));

                var outcome = new CompletableFuture<Throwable>();
                Thread appender = new Thread(() -> {
                    try {
                        append(journaler, src, exec(3L, 103L, 1_000_300L, 3L));
                        outcome.complete(null);
                    } catch (Throwable t) {
                        outcome.complete(t);
                    }
                }, "spinning-append");
                appender.setDaemon(true);
                appender.start();

                Thread.sleep(100); // let it start spinning on the late B
                journaler.beginClose();

                assertThat(outcome.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Journal closed");
            }
        }
    }

    @Test
    @Timeout(5)
    void throwsWhenTheNextGenerationAlreadyExists() throws Exception {
        Path base = tempDir.resolve("existing.bin");
        try (Arena arena = Arena.ofShared()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 80L)) {
                Files.write(tempDir.resolve("existing.bin.2"), new byte[0]); // not ours to overwrite

                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));
                append(journaler, src, exec(3L, 103L, 1_000_300L, 3L));
                append(journaler, src, exec(4L, 104L, 1_000_400L, 4L));

                var outcome = new CompletableFuture<Throwable>();
                Thread appender = new Thread(() -> {
                    try {
                        append(journaler, src, exec(5L, 105L, 1_000_500L, 5L));
                        outcome.complete(null);
                    } catch (Throwable t) {
                        outcome.complete(t);
                    }
                }, "overflow-append");
                appender.setDaemon(true);
                appender.start();

                assertThat(outcome.get(2, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
                assertThat(Files.size(tempDir.resolve("existing.bin.2"))).isZero();
            }
        }
    }

    @Test
    @Timeout(10)
    void closeWaitsForARotatorThatIsStillFinishing() throws Exception {
        Path base = tempDir.resolve("slow-start.bin");
        var threads = new CopyOnWriteArrayList<Thread>();
        ThreadFactory slowFactory = runnable -> {
            Thread thread = new Thread(() -> {
                try {
                    Thread.sleep(2500); // longer than the old 2s join bound
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                runnable.run();
            }, "slow-start-rotator");
            thread.setDaemon(true);
            threads.add(thread);
            return thread;
        };

        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            new MemoryMappedFileJournaler(base, 4096L, slowFactory).close();
        }

        assertThat(threads).hasSize(1).allMatch(thread -> !thread.isAlive());
    }

    @Test
    @Timeout(5)
    void throwsInsteadOfParkingForeverWhenTheRotatorCannotPrepareTheNextFile() throws Exception {
        Path base = tempDir.resolve("broken.bin");
        try (Arena arena = Arena.ofShared()) { // the fifth append runs on its own thread
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 80L)) {
                Files.createDirectory(tempDir.resolve("broken.bin.2")); // generation 2 cannot be opened
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));
                append(journaler, src, exec(3L, 103L, 1_000_300L, 3L)); // swap to .1; rotator fails on .2
                append(journaler, src, exec(4L, 104L, 1_000_400L, 4L)); // fills .1

                // Parking ignores interrupts, so a direct call would hang the test thread on RED.
                var outcome = new CompletableFuture<Throwable>();
                Thread appender = new Thread(() -> {
                    try {
                        append(journaler, src, exec(5L, 105L, 1_000_500L, 5L));
                        outcome.complete(null);
                    } catch (Throwable t) {
                        outcome.complete(t);
                    }
                }, "fifth-append");
                appender.setDaemon(true);
                appender.start();

                assertThat(outcome.get(2, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test
    void startsTheRotatorAndDrainOnTheProvidedThreadFactory() throws Exception {
        var threads = new CopyOnWriteArrayList<Thread>();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "logger-factory");
            thread.setDaemon(true);
            threads.add(thread);
            return thread;
        };
        Path journal = tempDir.resolve("factory.bin");
        var journaler = new MemoryMappedFileJournaler(tempDir, "factory.bin", 4096L, factory);
        var logger = new ZeroAllocationTradeLogger(factory, journaler);
        try {
            logger.start();
            awaitExists(tempDir.resolve("factory.bin.1"));
        } finally {
            logger.shutDown();
        }

        assertThat(threads).hasSizeGreaterThanOrEqualTo(2); // drain agent + rotator
    }

    @Test
    @Timeout(5)
    void rotationNeverRunsOnTheAppendThread() throws Exception {
        Path base = tempDir.resolve("sync-rotation.bin");
        ThreadFactory neverStarts = runnable -> new Thread(runnable, "never-started") {
            @Override
            public synchronized void start() {
                // Deliberately does not run: an append must never fall back to rotation I/O.
            }
        };

        try (Arena arena = Arena.ofShared()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler =
                         new MemoryMappedFileJournaler(base, 80L, neverStarts)) {
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L)); // A is now exactly full

                var outcome = new CompletableFuture<Throwable>();
                Thread appender = new Thread(() -> {
                    try {
                        append(journaler, src, exec(3L, 103L, 1_000_300L, 3L));
                        outcome.complete(null);
                    } catch (Throwable t) {
                        outcome.complete(t);
                    }
                }, "third-append");
                appender.setDaemon(true);
                appender.start();

                appender.join(200);
                assertThat(appender.isAlive())
                        .as("append must block instead of rotating synchronously")
                        .isTrue();
                assertThat(tempDir.resolve("sync-rotation.bin.1"))
                        .as("no rotation may happen on the append thread")
                        .doesNotExist();

                journaler.beginClose();
                journaler.close();
                assertThat(outcome.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Journal closed");
            }
        }
    }

    @Test
    void rejectsAppendsAfterClose() throws Exception {
        Path base = tempDir.resolve("closed.bin");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 4096L);
            journaler.close();
            journaler.close(); // idempotent

            assertThatThrownBy(() -> append(journaler, src, exec(1L, 101L, 1_000_100L, 1L)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Journal closed");
        }
    }

    @Test
    void reusesTheSameStacklessClosedExceptionAcrossAppends() throws Exception {
        Path base = tempDir.resolve("closed-reuse.bin");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 4096L)) {
                journaler.close();

                Throwable first = catchThrowable(() -> append(journaler, src, exec(1L, 101L, 1_000_100L, 1L)));
                Throwable second = catchThrowable(() -> append(journaler, src, exec(2L, 102L, 1_000_200L, 2L)));

                assertThat(first).isInstanceOf(IllegalStateException.class)
                        .hasMessage("Journal closed")
                        .isSameAs(second);
                assertThat(first.getStackTrace()).isEmpty();
            }
        }
    }

    @Test
    @Timeout(5)
    void reusesTheSameStacklessFailureExceptionAcrossAppends() throws Exception {
        Path base = tempDir.resolve("failure-reuse.bin");
        try (Arena arena = Arena.ofShared()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 40L)) {
                Files.createDirectory(tempDir.resolve("failure-reuse.bin.2"));
                append(journaler, src, exec(1L, 101L, 1_000_100L, 1L)); // fills .0
                append(journaler, src, exec(2L, 102L, 1_000_200L, 2L)); // swaps to .1; rotator fails opening .2

                var outcome = new CompletableFuture<Throwable>();
                Thread appender = new Thread(() -> {
                    try {
                        append(journaler, src, exec(3L, 103L, 1_000_300L, 3L));
                        outcome.complete(null);
                    } catch (Throwable t) {
                        outcome.complete(t);
                    }
                }, "overflow-append");
                appender.setDaemon(true);
                appender.start();

                Throwable first = outcome.get(2, TimeUnit.SECONDS);
                Throwable second = catchThrowable(() -> append(journaler, src, exec(4L, 104L, 1_000_400L, 4L)));

                assertThat(first).isInstanceOf(IllegalStateException.class)
                        .hasMessage("Journal rotation failed")
                        .isSameAs(second)
                        .hasCauseInstanceOf(Exception.class);
                assertThat(first.getStackTrace()).isEmpty();
            }
        }
    }

    @Test
    void reusesTheSameStacklessOversizedRecordException() throws Exception {
        Path base = tempDir.resolve("oversized.bin");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(base, 40L)) {
                Throwable first = catchThrowable(
                        () -> journaler.appendMessage(MessageLayout.MSG_TYPE_ORDER_EXECUTED, src, 0L, 64L));
                Throwable second = catchThrowable(
                        () -> journaler.appendMessage(MessageLayout.MSG_TYPE_ORDER_EXECUTED, src, 0L, 72L));

                assertThat(first).isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("Record does not fit in the journal file")
                        .isSameAs(second);
                assertThat(first.getStackTrace()).isEmpty();
            }
        }
    }

    @Test
    void rejectsADirectoryAsTheJournalPath() throws Exception {
        Path directory = Files.createDirectory(tempDir.resolve("journal-dir"));
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            assertThatThrownBy(() -> {
                try (MemoryMappedFileJournaler ignored =
                             new MemoryMappedFileJournaler(directory, 4096L)) {
                    // expected to be rejected before a journal is opened
                }
            }).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Journal path is a directory")
                    .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
        }
    }

    @Test
    void replaysLaterGenerationsWhenAGenerationIsMissing() throws Exception {
        Path base = tempDir.resolve("gap.bin");
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler first = new MemoryMappedFileJournaler(base, 80L)) {
                append(first, src, exec(1L, 101L, 1_000_100L, 1L));
                append(first, src, exec(2L, 102L, 1_000_200L, 2L));
                awaitExists(tempDir.resolve("gap.bin.1")); // the empty generation to delete later
            }
            // .1 exists, so this run starts at .2 while .1 stays empty.
            try (MemoryMappedFileJournaler second = new MemoryMappedFileJournaler(base, 80L)) {
                append(second, src, exec(3L, 103L, 1_000_300L, 3L));
                append(second, src, exec(4L, 104L, 1_000_400L, 4L));
            }
        }
        Files.delete(tempDir.resolve("gap.bin.1")); // the gap must not hide .2

        var out = new StringBuilder();
        new JournalReplayer(out).replayAll(base);
        assertThat(out.toString())
                .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                        + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                        + "ORDER_EXECUTED,2,102,1000200,2,,,\n"
                        + "ORDER_EXECUTED,3,103,1000300,3,,,\n"
                        + "ORDER_EXECUTED,4,104,1000400,4,,,\n");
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

    private static Entry modified(long seq, long orderId, long priceTicks, long quantity) {
        return new Entry(MessageLayout.MSG_TYPE_ORDER_MODIFIED,
                new long[]{seq, orderId, priceTicks, quantity});
    }

    private Path writeJournal(String name, Entry... entries) throws Exception {
        Path file = tempDir.resolve(name);
        appendEntries(file, 4096L, entries);
        return file;
    }

    private void appendEntries(Path file, long capacityBytes, Entry... entries) throws Exception {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment src = arena.allocate(64L, 8L);
            try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(file, capacityBytes)) {
                for (Entry entry : entries) {
                    append(journaler, src, entry);
                }
            }
        }
    }

    private static void append(MemoryMappedFileJournaler journaler, MemorySegment src, Entry entry) {
        for (int i = 0; i < entry.fields().length; i++) {
            src.set(ValueLayout.JAVA_LONG, i * 8L, entry.fields()[i]);
        }
        journaler.appendMessage(entry.type(), src, 0L, entry.fields().length * 8L);
    }

    private static void awaitExists(Path path) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!Files.exists(path)) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for " + path);
            }
            Thread.sleep(5);
        }
    }
}
