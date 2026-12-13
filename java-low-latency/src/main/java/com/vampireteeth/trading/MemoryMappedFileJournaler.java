package com.vampireteeth.trading;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static java.lang.foreign.ValueLayout.JAVA_SHORT;

public final class MemoryMappedFileJournaler implements AutoCloseable {

    private static final int HEADER_SIZE = 4;

    private final Arena arena;
    private final FileChannel fileChannel;
    private final MemorySegment srcSegment;
    private final MemorySegment mappedSegment;
    private final long capacityBytes;

    // Monotonically increasing write position (Single Writer)
    private long writeOffset = 0L;

    public MemoryMappedFileJournaler(MemorySegment srcSegment, Path logFilePath, long maxFileSizeBytes) throws Exception {
        this.srcSegment = srcSegment;
        this.capacityBytes = maxFileSizeBytes;

        // 1. Create a Shared Arena for deterministic native memory management
        this.arena = Arena.ofShared();

        // 2. Open FileChannel with Read/Write/Create options
        this.fileChannel = FileChannel.open(
                logFilePath,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.CREATE
        );

        // 3. Memory-map the log file directly into a MemorySegment bound to the Arena scope
        this.mappedSegment = fileChannel.map(
                FileChannel.MapMode.READ_WRITE,
                0L,
                maxFileSizeBytes,
                arena
        );
    }

    /**
     * Core Method: copy the srcSegment as source data.
     * Works seamlessly for off-heap native memory, heap byte arrays, or mapped buffers.
     */
    public boolean appendMessage(int msgTypeId, long srcOffset, long length) {
        long unalignedRecordSize = HEADER_SIZE + length;
        // Enforce 8-byte cache-line alignment
        // Align to the next multiple of 8: 28 -> 32, 15 -> 16, 3 -> 8
        long alignedRecordSize = (unalignedRecordSize + 7L) & ~7L;

        if (writeOffset + alignedRecordSize > capacityBytes) {
            // return false; // Journal full
            writeOffset = 0L; // Overwriting the old messages
        }

        long currentPos = writeOffset;

        // 1. Write Header: msgTypeId (2 bytes) + msgLength (2 bytes)
        mappedSegment.set(JAVA_SHORT, currentPos, (short)msgTypeId);
        mappedSegment.set(JAVA_SHORT, currentPos + 2L, (short) length);

        // 2. Direct Native Memory Copy (memcpy) from source segment to mapped file segment
        MemorySegment.copy(srcSegment, srcOffset, mappedSegment, currentPos + HEADER_SIZE, length);

        // 3. Advance write position by 8-byte aligned size
        this.writeOffset = currentPos + alignedRecordSize;
        return true;
    }

    /**
     * Asynchronously flushes dirty memory pages to disk (msync) without stalling hot path.
     */
    public void forceSync() {
        mappedSegment.force();
    }

    public long getWriteOffset() {
        return writeOffset;
    }

    @Override
    public void close() throws Exception {
        forceSync();        // 1. Flush unwritten memory pages to persistent disk
        arena.close();       // 2. Deterministically unmap MemorySegment & release native memory
        fileChannel.close(); // 3. Close underlying OS file descriptor
    }
}