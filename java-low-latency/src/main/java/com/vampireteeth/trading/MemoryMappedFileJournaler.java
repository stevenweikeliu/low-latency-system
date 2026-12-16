package com.vampireteeth.trading;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

import static java.lang.foreign.ValueLayout.JAVA_SHORT;

public final class MemoryMappedFileJournaler implements AutoCloseable {

    private static final int HEADER_SIZE = 4;
    private static final int MAX_PAYLOAD = Math.max(
            Math.max(MessageLayout.EXEC_MSG_LEN, MessageLayout.STR_MSG_LEN),
            Math.max(MessageLayout.CANCEL_MSG_LEN, MessageLayout.NEW_MSG_LEN));
    private static final int MAX_ALIGNED_RECORD_SIZE = (HEADER_SIZE + MAX_PAYLOAD + 7) & ~7;
    private static final long ROTATOR_JOIN_MILLIS = TimeUnit.SECONDS.toMillis(2);

    private final MemorySegment srcSegment;
    private final Path basePath;
    private final long capacityBytes;

    private final ReentrantLock handoff = new ReentrantLock();
    private final Condition nextReady = handoff.newCondition();
    private final Condition retiredReady = handoff.newCondition();
    private final Thread rotator;
    private volatile boolean running = true;
    private volatile Throwable rotatorFailure;

    // Handoff slots: the appender takes `next` and publishes the old file as `retired`.
    private MappedFile next;
    private MappedFile retired;

    // Written by the appender only; volatile so close() sees the latest file.
    private volatile MappedFile current;
    private long writeOffset = 0L;

    // Rotator-owned generation counter.
    private long nextGeneration;

    public MemoryMappedFileJournaler(MemorySegment srcSegment, Path logFilePath, long maxFileSizeBytes) throws Exception {
        this(srcSegment, logFilePath, maxFileSizeBytes, defaultRotatorFactory());
    }

    public MemoryMappedFileJournaler(MemorySegment srcSegment, Path logFilePath, long maxFileSizeBytes,
                                     ThreadFactory threadFactory) throws Exception {
        if (maxFileSizeBytes < MAX_ALIGNED_RECORD_SIZE) {
            throw new IllegalArgumentException("Journal file must hold at least one record");
        }
        this.srcSegment = srcSegment;
        this.basePath = logFilePath;
        this.capacityBytes = maxFileSizeBytes;

        long startGeneration = findStartGeneration(logFilePath);
        this.current = open(startGeneration);
        this.nextGeneration = startGeneration + 1;
        this.rotator = threadFactory.newThread(this::rotationLoop);
        this.rotator.start();
    }

    /**
     * Core Method: copy the srcSegment as source data.
     * Works seamlessly for off-heap native memory, heap byte arrays, or mapped buffers.
     * <p>
     * No rotation I/O happens here: when the record does not fit, the pre-mapped next file
     * becomes current and the old one is handed to the rotator thread.
     */
    public boolean appendMessage(int msgTypeId, long srcOffset, long length) {
        long unalignedRecordSize = HEADER_SIZE + length;
        // Enforce 8-byte cache-line alignment
        // Align to the next multiple of 8: 28 -> 32, 15 -> 16, 3 -> 8
        long alignedRecordSize = (unalignedRecordSize + 7L) & ~7L;

        if (writeOffset + alignedRecordSize > capacityBytes) {
            swapToNextFile();
        }

        MappedFile target = current;
        MemorySegment mapped = target.segment;
        long currentPos = writeOffset;

        // 1. Write Header: msgTypeId (2 bytes) + msgLength (2 bytes)
        mapped.set(JAVA_SHORT, currentPos, (short) msgTypeId);
        mapped.set(JAVA_SHORT, currentPos + 2L, (short) length);

        // 2. Direct Native Memory Copy (memcpy) from source segment to mapped file segment
        MemorySegment.copy(srcSegment, srcOffset, mapped, currentPos + HEADER_SIZE, length);

        // 3. Advance write position by 8-byte aligned size
        this.writeOffset = currentPos + alignedRecordSize;
        return true;
    }

    private void swapToNextFile() {
        handoff.lock();
        try {
            while (next == null) {
                Throwable failure = rotatorFailure;
                if (failure != null) {
                    throw new IllegalStateException("Journal rotation failed", failure);
                }
                if (!running) {
                    throw new IllegalStateException("Journal closed");
                }
                nextReady.awaitUninterruptibly();
            }
            MappedFile target = next;
            next = null;
            retired = current;
            current = target;
            writeOffset = 0L;
            retiredReady.signalAll();
        } finally {
            handoff.unlock();
        }
    }

    private void rotationLoop() {
        try {
            while (running) {
                MappedFile prepared = open(nextGeneration++);
                if (!publish(prepared)) {
                    closeQuietly(prepared);
                    return;
                }
                MappedFile old = takeRetired();
                if (old == null) {
                    return;
                }
                old.close();
            }
        } catch (Throwable failure) {
            failRotation(failure);
        }
    }

    /**
     * Records the failure and wakes the appender so it throws instead of parking forever.
     */
    private void failRotation(Throwable failure) {
        rotatorFailure = failure;
        running = false;
        handoff.lock();
        try {
            nextReady.signalAll();
        } finally {
            handoff.unlock();
        }
    }

    private boolean publish(MappedFile prepared) {
        handoff.lock();
        try {
            if (!running) {
                return false;
            }
            next = prepared;
            nextReady.signalAll();
            return true;
        } finally {
            handoff.unlock();
        }
    }

    private MappedFile takeRetired() {
        handoff.lock();
        try {
            while (retired == null && running) {
                retiredReady.awaitUninterruptibly();
            }
            MappedFile old = retired;
            retired = null;
            return old;
        } finally {
            handoff.unlock();
        }
    }

    private MappedFile open(long generation) throws Exception {
        Arena arena = Arena.ofShared();
        FileChannel channel = null;
        try {
            channel = FileChannel.open(
                    fileFor(generation),
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE
            );
            MemorySegment segment = channel.map(
                    FileChannel.MapMode.READ_WRITE,
                    0L,
                    capacityBytes,
                    arena
            );
            return new MappedFile(generation, arena, channel, segment);
        } catch (Exception e) {
            if (channel != null) {
                channel.close();
            }
            arena.close();
            throw e;
        }
    }

    private Path fileFor(long generation) {
        return generation == 0L ? basePath : Path.of(basePath.toString() + "." + generation);
    }

    private static ThreadFactory defaultRotatorFactory() {
        return Thread.ofPlatform()
                .daemon(true)
                .name("journal-rotator-", 0)
                .factory();
    }

    /**
     * Picks the next file generation so a new process never overwrites an existing journal.
     */
    private static long findStartGeneration(Path basePath) throws IOException {
        Path directory = basePath.toAbsolutePath().getParent();
        String baseName = basePath.getFileName().toString();
        if (directory == null) {
            return 0L;
        }
        long maxGeneration = -1L;
        try (Stream<Path> files = Files.list(directory)) {
            var iterator = files.iterator();
            while (iterator.hasNext()) {
                long parsed = generationOf(iterator.next().getFileName().toString(), baseName);
                if (parsed > maxGeneration) {
                    maxGeneration = parsed;
                }
            }
        }
        return maxGeneration + 1L;
    }

    private static long generationOf(String fileName, String baseName) {
        if (fileName.equals(baseName)) {
            return 0L;
        }
        if (!fileName.startsWith(baseName + ".")) {
            return -1L;
        }
        String suffix = fileName.substring(baseName.length() + 1);
        if (suffix.isEmpty()) {
            return -1L;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                return -1L;
            }
        }
        try {
            return Long.parseLong(suffix);
        } catch (NumberFormatException e) {
            return -1L; // larger than a long: not a generation we produce
        }
    }

    private static void closeQuietly(MappedFile file) {
        try {
            file.close();
        } catch (Exception ignored) {
            // shutting down; nothing useful to do with a close failure
        }
    }

    /**
     * Asynchronously flushes dirty memory pages to disk (msync) without stalling hot path.
     */
    public void forceSync() {
        current.force();
    }

    public long getWriteOffset() {
        return writeOffset;
    }

    @Override
    public void close() throws Exception {
        running = false;
        handoff.lock();
        try {
            nextReady.signalAll();
            retiredReady.signalAll();
        } finally {
            handoff.unlock();
        }

        try {
            rotator.join(ROTATOR_JOIN_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        MappedFile leftoverNext;
        MappedFile leftoverRetired;
        handoff.lock();
        try {
            leftoverNext = next;
            next = null;
            leftoverRetired = retired;
            retired = null;
        } finally {
            handoff.unlock();
        }

        if (leftoverNext != null) {
            closeQuietly(leftoverNext);
        }
        if (leftoverRetired != null) {
            closeQuietly(leftoverRetired);
        }
        closeQuietly(current);
    }

    private static final class MappedFile {
        final long generation;
        final Arena arena;
        final FileChannel channel;
        final MemorySegment segment;

        private MappedFile(long generation, Arena arena, FileChannel channel, MemorySegment segment) {
            this.generation = generation;
            this.arena = arena;
            this.channel = channel;
            this.segment = segment;
        }

        void force() {
            segment.force();
        }

        void close() throws Exception {
            segment.force();   // 1. Flush unwritten memory pages to persistent disk
            arena.close();     // 2. Deterministically unmap MemorySegment & release native memory
            channel.close();   // 3. Close underlying OS file descriptor
        }
    }
}
