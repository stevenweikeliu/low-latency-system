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
import java.util.Objects;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static java.lang.foreign.ValueLayout.JAVA_SHORT;

/**
 * Single-writer binary journal whose files rotate in the background.
 * <p>
 * Two files are mapped at any time: {@code current} (the file the appender writes) and
 * {@code next} (pre-opened by the rotator). On overflow the appender takes {@code next} and
 * publishes the old file into {@code retired}; the rotator force-closes it and prepares the
 * following generation. The appender never opens, maps, forces, unmaps or closes a file.
 * <p>
 * Ordering rule that keeps the slots single-producer/single-consumer: the rotator publishes
 * {@code next} <em>before</em> it consumes {@code retired}, so a swap can only happen after the
 * previous retired file was taken. That is why the appender may publish {@code retired} without
 * a compare-and-set. {@code next} is publish-only — the appender never clears it; a slot still
 * holding {@code current} means no newer file has been published yet.
 */
public final class MemoryMappedFileJournaler implements AutoCloseable {

    private static final int HEADER_SIZE = 4;
    private static final int MAX_PAYLOAD = Math.max(
            Math.max(MessageLayout.EXEC_MSG_LEN, MessageLayout.STR_MSG_LEN),
            Math.max(MessageLayout.CANCEL_MSG_LEN, MessageLayout.NEW_MSG_LEN));
    private static final int MAX_ALIGNED_RECORD_SIZE = (HEADER_SIZE + MAX_PAYLOAD + 7) & ~7;

    /** Spins before the idle rotator parks; real work happens once per whole file. */
    private static final int ROTATOR_SPINS_BEFORE_PARK = 1024;

    private static final IllegalStateException JOURNAL_CLOSED =
            StacklessExceptions.illegalState("Journal closed");
    private static final IllegalArgumentException RECORD_DOES_NOT_FIT =
            StacklessExceptions.illegalArgument("Record does not fit in the journal file");

    private final Path basePath;
    private final long capacityBytes;

    private final Thread rotator;
    private volatile boolean running = true;
    // Preallocated stackless wrapper, written before `running` is cleared on failure.
    private volatile IllegalStateException rotatorFailure;

    /**
     * The two handoff slots live in their own padded object so the appender's per-record
     * {@code writeOffset} line and the rotator's handoff line never share a cache line.
     * {@code next} is published by the rotator and only read by the appender; {@code retired}
     * is published by the appender and only read by the rotator.
     */
    private final Handoff handoff = new Handoff();

    // Written by the appender only; volatile so close() sees the latest file.
    private volatile MappedFile current;
    private long writeOffset = 0L;

    // Rotator-owned generation counter.
    private long nextGeneration;

    public MemoryMappedFileJournaler(Path logFilePath, long maxFileSizeBytes) throws Exception {
        this(logFilePath, maxFileSizeBytes, defaultRotatorFactory());
    }

    public MemoryMappedFileJournaler(Path logFilePath, long maxFileSizeBytes,
                                     ThreadFactory threadFactory) throws Exception {
        if (maxFileSizeBytes < MAX_ALIGNED_RECORD_SIZE) {
            throw StacklessExceptions.illegalArgument("Journal file must hold at least one record");
        }
        if (Files.isDirectory(logFilePath)) {
            throw StacklessExceptions.illegalArgument("Journal path is a directory: " + logFilePath);
        }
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

    public MemoryMappedFileJournaler(Path logDirectory, String filePrefix,
                                     long maxFileSizeBytes) throws Exception {
        this(logDirectory, filePrefix, maxFileSizeBytes, defaultRotatorFactory());
    }

    public MemoryMappedFileJournaler(Path logDirectory, String filePrefix, long maxFileSizeBytes,
                                     ThreadFactory threadFactory) throws Exception {
        this(resolveJournalPath(logDirectory, filePrefix), maxFileSizeBytes, threadFactory);
    }

    /**
     * Core Method: copy the source segment into the current journal file.
     * Works seamlessly for off-heap native memory, heap byte arrays, or mapped buffers.
     * <p>
     * No rotation I/O happens here: when the record does not fit, the pre-mapped next file
     * becomes current and the old one is handed to the rotator thread.
     */
    public boolean appendMessage(int msgTypeId, MemorySegment srcSegment, long srcOffset, long length) {
        if (!running) {
            throw closedOrFailed();
        }
        long unalignedRecordSize = HEADER_SIZE + length;
        // Enforce 8-byte cache-line alignment
        // Align to the next multiple of 8: 28 -> 32, 15 -> 16, 3 -> 8
        long alignedRecordSize = (unalignedRecordSize + 7L) & ~7L;

        if (alignedRecordSize > capacityBytes) {
            throw RECORD_DOES_NOT_FIT;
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
        MappedFile target = handoff.acquireNext();
        while (target == null || target == current) {
            // `next` is publish-only: the rotator never reads it, and the appender never clears
            // it. A slot still holding `current` simply means no newer file has been published.
            // Read `running` first: failRotation writes the failure before clearing `running`,
            // so seeing it false guarantees the cause is visible.
            if (!running) {
                throw closedOrFailed();
            }
            Thread.onSpinWait();
            target = handoff.acquireNext();
        }
        handoff.publishRetired(current);
        current = target;
        writeOffset = 0L;
    }

    private IllegalStateException closedOrFailed() {
        IllegalStateException failure = rotatorFailure;
        return failure != null ? failure : JOURNAL_CLOSED;
    }

    private void rotationLoop() {
        try {
            while (running) {
                MappedFile prepared = open(nextGeneration++);
                if (!running) {
                    closeQuietly(prepared);
                    return;
                }
                handoff.publishNext(prepared);

                MappedFile old = handoff.acquireRetired();
                int spins = 0;
                while (old == null) {
                    if (!running) {
                        return; // close() force-closes whatever is still in the slots
                    }
                    // Waiting here is inherently long (a whole file must fill), so back off
                    // instead of burning a pinned core.
                    if (++spins <= ROTATOR_SPINS_BEFORE_PARK) {
                        Thread.onSpinWait();
                    } else {
                        LockSupport.parkNanos(1L);
                    }
                    old = handoff.acquireRetired();
                }
                handoff.publishRetired(null);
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
        rotatorFailure = StacklessExceptions.illegalState("Journal rotation failed", failure);
        running = false;
        // Best effort: do not leave a fully written generation mapped and unforced. close()
        // remains the backstop for a file the appender publishes after this point.
        closeQuietly(handoff.takeRetired());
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

    private static Path resolveJournalPath(Path logDirectory, String filePrefix) {
        Objects.requireNonNull(logDirectory, "logDirectory");
        Objects.requireNonNull(filePrefix, "filePrefix");
        if (filePrefix.isBlank()) {
            throw StacklessExceptions.illegalArgument("Journal file prefix must not be blank");
        }
        Path prefix = Path.of(filePrefix);
        if (prefix.isAbsolute() || prefix.getNameCount() != 1
                || prefix.equals(Path.of(".")) || prefix.equals(Path.of(".."))) {
            throw StacklessExceptions.illegalArgument("Journal file prefix must be a file name: " + filePrefix);
        }
        if (!Files.isDirectory(logDirectory)) {
            throw StacklessExceptions.illegalArgument("Journal directory does not exist: " + logDirectory);
        }
        return logDirectory.resolve(prefix);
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

    public long getWriteOffset() {
        return writeOffset;
    }

    /**
     * Stops the rotator and any spinning appender without closing the mappings. Call this before
     * stopping the thread that appends, so a stalled appender cannot block shutdown.
     */
    public void beginClose() {
        running = false;
    }

    /**
     * Closes every mapped file. Must not be called while another thread is still appending:
     * call {@link #beginClose()} and stop the appender first. Idempotent. A failed unmap is
     * rethrown after every file has been attempted, so it cannot pass silently.
     */
    @Override
    public void close() throws Exception {
        beginClose();
        joinRotator();

        MappedFile leftoverNext = handoff.takeNext();
        MappedFile leftoverRetired = handoff.takeRetired();
        MappedFile last = current;
        current = null;

        // `next` is publish-only, so it normally still holds `current`: close each file once.
        Exception failure = closeRecording(leftoverNext, last, null);
        failure = closeRecording(leftoverRetired, last, failure);
        failure = closeRecording(last, null, failure);
        if (failure != null) {
            throw failure;
        }
    }

    private static Exception closeRecording(MappedFile file, MappedFile keep, Exception previous) {
        if (file == null || file == keep) {
            return previous;
        }
        try {
            file.close();
        } catch (Exception e) {
            if (previous == null) {
                return e;
            }
            previous.addSuppressed(e);
        }
        return previous;
    }

    /**
     * Waits for the rotator to finish. The wait is unbounded: after {@code running} is false the
     * rotator no longer waits on the handoff, so its remaining work is one attempt to force,
     * unmap and close a file. That attempt can still block on a stalled filesystem.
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

    /**
     * Handoff slots plus padding. Field placement is JVM-dependent, but the padding keeps the
     * holder's first line free of slots so a neighbouring object's hot field cannot share a line
     * with {@code next}/{@code retired}.
     */
    private static final class Handoff {

        private static final VarHandle NEXT;
        private static final VarHandle RETIRED;

        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                NEXT = lookup.findVarHandle(Handoff.class, "next", MappedFile.class);
                RETIRED = lookup.findVarHandle(Handoff.class, "retired", MappedFile.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private MappedFile next;
        private MappedFile retired;
        long p0, p1, p2, p3, p4, p5, p6, p7;

        MappedFile acquireNext() {
            return (MappedFile) NEXT.getAcquire(this);
        }

        void publishNext(MappedFile file) {
            NEXT.setRelease(this, file);
        }

        MappedFile acquireRetired() {
            return (MappedFile) RETIRED.getAcquire(this);
        }

        void publishRetired(MappedFile file) {
            RETIRED.setRelease(this, file);
        }

        MappedFile takeNext() {
            return (MappedFile) NEXT.getAndSet(this, null);
        }

        MappedFile takeRetired() {
            return (MappedFile) RETIRED.getAndSet(this, null);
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
            Exception failure = null;
            try {
                segment.force();   // 1. Flush unwritten memory pages to persistent disk
            } catch (Exception e) {
                failure = e;
            }
            try {
                arena.close();     // 2. Deterministically unmap MemorySegment & release native memory
            } catch (Exception e) {
                failure = accumulate(failure, e);
            }
            try {
                channel.close();   // 3. Close underlying OS file descriptor
            } catch (Exception e) {
                failure = accumulate(failure, e);
            }
            if (failure != null) {
                throw failure;
            }
        }

        private static Exception accumulate(Exception previous, Exception next) {
            if (previous == null) {
                return next;
            }
            previous.addSuppressed(next);
            return previous;
        }
    }
}
