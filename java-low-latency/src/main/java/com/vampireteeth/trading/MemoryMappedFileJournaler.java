package com.vampireteeth.trading;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ThreadFactory;
import java.util.stream.Stream;

import static java.lang.foreign.ValueLayout.JAVA_SHORT;

public final class MemoryMappedFileJournaler implements AutoCloseable {

    private static final int HEADER_SIZE = 4;
    private static final int MAX_PAYLOAD = Math.max(
            Math.max(MessageLayout.EXEC_MSG_LEN, MessageLayout.STR_MSG_LEN),
            Math.max(MessageLayout.CANCEL_MSG_LEN, MessageLayout.NEW_MSG_LEN));
    private static final int MAX_ALIGNED_RECORD_SIZE = (HEADER_SIZE + MAX_PAYLOAD + 7) & ~7;

    private static final VarHandle NEXT;
    private static final VarHandle RETIRED;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            NEXT = lookup.findVarHandle(MemoryMappedFileJournaler.class, "next", MappedFile.class);
            RETIRED = lookup.findVarHandle(MemoryMappedFileJournaler.class, "retired", MappedFile.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final MemorySegment srcSegment;
    private final Path basePath;
    private final long capacityBytes;

    private final Thread rotator;
    private volatile boolean running = true;
    private volatile Throwable rotatorFailure;

    // Lock-free handoff slots: the appender takes `next`, the rotator takes `retired`.
    // NEXT: one producer (rotator), one consumer (appender). RETIRED: the reverse.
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

        Thread created;
        try {
            created = threadFactory.newThread(this::rotationLoop);
            created.start();
        } catch (Throwable failure) {
            closeQuietly(this.current);
            this.current = null;
            throw failure;
        }
        this.rotator = created;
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

        if (alignedRecordSize > capacityBytes) {
            throw new IllegalArgumentException(
                    "Record of " + alignedRecordSize + " bytes does not fit in a " + capacityBytes + "-byte file");
        }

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

    /**
     * Takes the pre-mapped next file and hands the old one to the rotator. Spins (no lock, no
     * park) only while the rotator has not published the next file yet.
     */
    private void swapToNextFile() {
        MappedFile target = (MappedFile) NEXT.getAndSet(this, null);
        while (target == null) {
            Throwable failure = rotatorFailure;
            if (failure != null) {
                throw new IllegalStateException("Journal rotation failed", failure);
            }
            if (!running) {
                throw new IllegalStateException("Journal closed");
            }
            Thread.onSpinWait();
            target = (MappedFile) NEXT.getAndSet(this, null);
        }
        RETIRED.setRelease(this, current);
        current = target;
        writeOffset = 0L;
    }

    private void rotationLoop() {
        try {
            while (running) {
                MappedFile prepared = open(nextGeneration++);
                if (!running) {
                    closeQuietly(prepared);
                    return;
                }
                NEXT.setRelease(this, prepared);

                MappedFile old = (MappedFile) RETIRED.getAcquire(this);
                while (old == null) {
                    if (!running) {
                        return; // close() force-closes whatever is still in the slots
                    }
                    Thread.onSpinWait();
                    old = (MappedFile) RETIRED.getAcquire(this);
                }
                old = (MappedFile) RETIRED.getAndSet(this, null);
                old.close();
            }
        } catch (Throwable failure) {
            failRotation(failure);
        }
    }

    /**
     * Records the failure and flips {@code running} so a spinning appender throws instead of
     * spinning forever.
     */
    private void failRotation(Throwable failure) {
        rotatorFailure = failure;
        running = false;
    }

    private MappedFile open(long generation) throws Exception {
        Arena arena = Arena.ofShared();
        FileChannel channel = null;
        try {
            channel = FileChannel.open(
                    fileFor(generation),
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE_NEW
            );
            MemorySegment segment = channel.map(
                    FileChannel.MapMode.READ_WRITE,
                    0L,
                    capacityBytes,
                    arena
            );
            return new MappedFile(arena, channel, segment);
        } catch (Throwable failure) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (Throwable suppressed) {
                    failure.addSuppressed(suppressed);
                }
            }
            try {
                arena.close();
            } catch (Throwable suppressed) {
                failure.addSuppressed(suppressed);
            }
            throw failure;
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
        if (file == null) {
            return;
        }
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
        MappedFile file = current;
        if (file != null) {
            file.force();
        }
    }

    public long getWriteOffset() {
        return writeOffset;
    }

    /**
     * Stops the rotator and any spinning appender without closing the mappings. Call this before
     * stopping the thread that appends, so a parked appender cannot block shutdown.
     */
    public void beginClose() {
        running = false;
    }

    @Override
    public void close() throws Exception {
        beginClose();
        joinRotator();

        MappedFile leftoverNext = (MappedFile) NEXT.getAndSet(this, null);
        MappedFile leftoverRetired = (MappedFile) RETIRED.getAndSet(this, null);
        MappedFile last = current;
        current = null;

        closeQuietly(leftoverNext);
        closeQuietly(leftoverRetired);
        closeQuietly(last);
    }

    /**
     * Waits for the rotator to finish. The wait is unbounded: after {@code running} is false the
     * rotator no longer waits on anything, so its remaining work is at most one close of a file.
     */
    private void joinRotator() {
        boolean interrupted = false;
        while (rotator.isAlive()) {
            try {
                rotator.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class MappedFile {
        final Arena arena;
        final FileChannel channel;
        final MemorySegment segment;

        private MappedFile(Arena arena, FileChannel channel, MemorySegment segment) {
            this.arena = arena;
            this.channel = channel;
            this.segment = segment;
        }

        void force() {
            segment.force();
        }

        void close() throws Exception {
            try {
                segment.force();   // 1. Flush unwritten memory pages to persistent disk
            } finally {
                try {
                    arena.close(); // 2. Deterministically unmap MemorySegment & release native memory
                } finally {
                    channel.close(); // 3. Close underlying OS file descriptor
                }
            }
        }
    }
}
