# Journal File Rotation (A/B + rotator) Implementation Plan

> **Status:** Tasks 1–3 (lock/condition handoff) were **superseded by Task 4** (lock-free handoff); Task 4's `getAndSet` handoff was itself refined by **Task 5** (publish-only `next`, padded `Handoff`, backoff, close guard). The spec is the current design; Tasks 1–3 are kept only as history.
>
> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Move journal rotation I/O off the append path by keeping two mapped files (current A, next B) and a rotator thread that prepares B and force-closes the retired A.

**Architecture:** `MemoryMappedFileJournaler` owns an appender-only `MappedFile current`. A rotator thread publishes a pre-opened/mapped `next` into a padded `Handoff` holder, then waits for the appender to publish the retired file, force-closes it, and opens the following generation as the new `next`. `appendMessage` swaps two references and resets the offset; if B is not ready it spins with `Thread.onSpinWait()` until it is. No lock, no RMW, and no force/unmap/close/open/map runs on the append thread.

**Tech Stack:** Java 25, `java.lang.foreign.Arena`/`MemorySegment`, `java.nio.channels.FileChannel`, `net.openhft:affinity` thread factory, JUnit 5 + AssertJ, Gradle Kotlin DSL.

**Spec:** `docs/superpowers/specs/2026-12-16-journal-file-rotation-design.md`

## Global Constraints

- `appendMessage` performs no `force`, unmap, close, open or map. Rotation I/O only on the rotator thread.
- The single writer is the `LogDrainingAgent` thread; no other thread calls `appendMessage`.
- Backpressure means the drain thread parks, the Agrona ring fills, and `tryClaim` drops are counted. The matching thread must never block.
- Two `MappedFile`s are mapped at any time; files are never reopened or overwritten.
- Generation naming stays `<base>`, `<base>.1`, `<base>.2`, ...
- No new dependencies. Record format, record sizes and replay CSV are unchanged.
- The rotator runs on the `ThreadFactory` passed to the journaler; production passes the affinity factory.
- The working tree already contains the approved rolling-file change. Task commits touch the same files, so a commit includes that earlier work.
- Run `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest' --rerun-tasks` in `java-low-latency/` after each task.

## Review Focus

- Rotator cannot open the next file (bad path, full disk): append throws promptly, never parks forever. Task 2.
- `close()` just after a swap, while the rotator is closing/opening: bounded join, no live rotator thread, last file complete. Task 1's `closeStopsTheRotator`.
- Pre-created trailing empty file: replay emits no rows for it. Task 1's replay assertions.
- A record that fits exactly: no premature swap, no empty generation between records. Task 1's `doesNotSwapWhenTheLastRecordFitsExactly`.
- A generation path that is a directory: fail fast rather than map the wrong thing. Task 2.

---

### Task 1: A/B rotation with a rotator thread and backpressure

**Files:**
- Modify: `src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java`
- Test: `src/test/java/com/vampireteeth/trading/JournalReplayerTest.java`

**Interfaces:**
- Consumes: existing `MessageLayout.*_MSG_LEN`, `srcSegment` append contract.
- Produces:
  - `public MemoryMappedFileJournaler(MemorySegment srcSegment, Path logFilePath, long maxFileSizeBytes, ThreadFactory threadFactory) throws Exception`
  - The 3-arg constructor delegates with a default daemon `journal-rotator-N` factory.
  - Nested `MappedFile` holds `long generation`, `Arena arena`, `FileChannel channel`, `MemorySegment segment`, plus `force()` and `close()`.
  - `appendMessage` parks on `nextReady` while `next == null`; it throws `IllegalStateException("Journal closed")` if `running` is false.
  - `close()` stops and joins the rotator (2s), then closes leftover `next`, `retired` and `current`.

- [ ] **Step 1: Write the failing tests**

In `JournalReplayerTest`, add imports `org.junit.jupiter.api.Timeout`, `java.util.concurrent.CopyOnWriteArrayList`, `java.util.concurrent.ThreadFactory`, `java.util.concurrent.TimeUnit` and:

```java
@Test
void preparesTheNextFileOnStart() throws Exception {
    Path base = tempDir.resolve("prep.bin");
    try (Arena arena = Arena.ofConfined()) {
        MemorySegment src = arena.allocate(64L, 8L);
        try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(src, base, 4096L)) {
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
                     new MemoryMappedFileJournaler(src, base, 80L, factory)) {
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
                     new MemoryMappedFileJournaler(src, base, 80L, slowFactory)) {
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
    appendEntries(base, 80L,
            exec(1L, 101L, 1_000_100L, 1L),
            exec(2L, 102L, 1_000_200L, 2L));

    assertThat(tempDir.resolve("exact.bin.2")).doesNotExist();

    var out = new StringBuilder();
    new JournalReplayer(out).replayAll(base);
    assertThat(out.toString())
            .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                    + "ORDER_EXECUTED,1,101,1000100,1,,,\n"
                    + "ORDER_EXECUTED,2,102,1000200,2,,,\n");
}

private static void append(MemoryMappedFileJournaler journaler, MemorySegment src, Entry entry) {
    for (int i = 0; i < entry.fields().length; i++) {
        src.set(ValueLayout.JAVA_LONG, i * 8L, entry.fields()[i]);
    }
    journaler.appendMessage(entry.type(), 0L, entry.fields().length * 8L);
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
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest.preparesTheNextFileOnStart' --rerun-tasks`
Expected: FAIL — `prep.bin.1` does not exist (or a compile error on the 4-arg constructor).

- [ ] **Step 3: Implement the rotation mechanism**

- Nested `MappedFile` (generation, `Arena`, `FileChannel`, `MemorySegment`; `force()`, `close()`); `open(long generation)` maps `capacityBytes`.
- Constructor: scan generations, `current = open(start)`, `nextGeneration = start + 1`, start the rotator.
- Rotator loop: open the next generation, publish it as `next` and signal `nextReady`; wait for `retired`; close it outside the lock; repeat. Exit when `running` is false, closing any file it had just prepared.
- `appendMessage`: if the record does not fit, take the lock and park on `nextReady` until `next != null`; throw `IllegalStateException("Journal closed")` if `!running`; then `retired = current`, `current = next`, `next = null`, `writeOffset = 0`, signal `retiredReady`.
- `close()`: `running = false`, signal both conditions, `rotator.join(2000)`, close leftover `next`/`retired`/`current`. `forceSync()` forces the current file only; the rotator forces a retired file before closing.

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest' --rerun-tasks`
Expected: PASS, including the existing rolling/replay tests.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java src/test/java/com/vampireteeth/trading/JournalReplayerTest.java
git commit -m "rotate journal files on a background thread without I/O on append"
```

---

### Task 2: Fail fast when the rotator cannot prepare the next file

**Files:**
- Modify: `src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java`
- Test: `src/test/java/com/vampireteeth/trading/JournalReplayerTest.java`

**Interfaces:**
- Consumes: Task 1's `nextReady` condition and handoff lock.
- Produces: `appendMessage` throws `IllegalStateException` with the rotator failure as its cause instead of parking; close tolerates a failed rotator.

- [ ] **Step 1: Write the failing test**

```java
@Test
@Timeout(5)
void throwsInsteadOfParkingForeverWhenTheRotatorCannotPrepareTheNextFile() throws Exception {
    Path base = tempDir.resolve("broken.bin");
    try (Arena arena = Arena.ofConfined()) {
        MemorySegment src = arena.allocate(64L, 8L);
        try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(src, base, 80L)) {
            Files.createDirectory(tempDir.resolve("broken.bin.2")); // generation 2 cannot be opened
            append(journaler, src, exec(1L, 101L, 1_000_100L, 1L));
            append(journaler, src, exec(2L, 102L, 1_000_200L, 2L));
            append(journaler, src, exec(3L, 103L, 1_000_300L, 3L)); // swap to .1; rotator fails on .2
            append(journaler, src, exec(4L, 104L, 1_000_400L, 4L)); // fills .1
            assertThatThrownBy(() -> append(journaler, src, exec(5L, 105L, 1_000_500L, 5L)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest.throwsInsteadOfParkingForeverWhenTheRotatorCannotPrepareTheNextFile' --rerun-tasks`
Expected: FAIL — the appender parks forever and the test hits its 5-second timeout.

- [ ] **Step 3: Implement failure propagation**

- Wrap the rotator body in `try/catch (Throwable)`: store `rotatorFailure`, lock, signal `nextReady`, and stop the rotator (set `running = false`).
- In the parking loop, check `rotatorFailure` on every wake-up and throw `new IllegalStateException("Journal rotation failed", rotatorFailure)`.
- `close()` must tolerate a failed rotator (close whatever remains; swallow secondary close exceptions).

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest' --rerun-tasks`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java src/test/java/com/vampireteeth/trading/JournalReplayerTest.java
git commit -m "fail fast when journal rotation cannot prepare the next file"
```

---

### Task 3: Use the logger's affinity factory and document rotation

**Files:**
- Modify: `src/main/java/com/vampireteeth/trading/ZeroAllocationTradeLogger.java`
- Modify: `AGENTS.md`
- Test: `src/test/java/com/vampireteeth/trading/JournalReplayerTest.java`

**Interfaces:**
- Consumes: Task 1's 4-arg `MemoryMappedFileJournaler` constructor.
- Produces: `ZeroAllocationTradeLogger` passes its `ThreadFactory` into the journaler, so the rotator is pinned by the same `AffinityThreadFactory` as the drain agent.

- [ ] **Step 1: Write the failing test**

```java
@Test
void startsTheRotatorOnTheLoggerThreadFactory() throws Exception {
    var threads = new CopyOnWriteArrayList<Thread>();
    ThreadFactory factory = runnable -> {
        Thread thread = new Thread(runnable, "logger-factory");
        thread.setDaemon(true);
        threads.add(thread);
        return thread;
    };
    Path journal = tempDir.resolve("factory.bin");
    var logger = new ZeroAllocationTradeLogger(factory, journal);
    try {
        logger.start();
        awaitExists(tempDir.resolve("factory.bin.1"));
    } finally {
        logger.shutDown();
    }

    assertThat(threads).hasSizeGreaterThanOrEqualTo(2); // drain agent + rotator
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest.startsTheRotatorOnTheLoggerThreadFactory' --rerun-tasks`
Expected: FAIL — only the drain agent uses the supplied factory; the rotator uses the default factory.

- [ ] **Step 3: Pass the factory through and update `AGENTS.md`**

- In `ZeroAllocationTradeLogger`'s constructor, call `new MemoryMappedFileJournaler(this.ringBufferSegment, journalPath, 1L << 27, threadFactory)`.
- In `AGENTS.md`'s "Trade journal" section, replace the roll description with: A/B mapped files, rotator thread pre-creating the next generation, swap without I/O, parking/backpressure semantics, bounded join on `close()`, and the failure mode (append throws; drain agent's `onError` swallows).
- Update the `JournalReplayerTest` bullet with the new tests.

- [ ] **Step 4: Run the full suite**

Run: `./gradlew clean build compileJmhJava --rerun-tasks`
Expected: BUILD SUCCESSFUL, 39 tests, 0 failures; `trading-journal.bin` mtime unchanged.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/vampireteeth/trading/ZeroAllocationTradeLogger.java src/test/java/com/vampireteeth/trading/JournalReplayerTest.java AGENTS.md
git commit -m "pin the journal rotator to the logger affinity factory"
```

---

### Task 4: Replace the lock-based handoff with lock-free slots; close safely

**Files:**
- Modify: `src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java`
- Modify: `src/main/java/com/vampireteeth/trading/ZeroAllocationTradeLogger.java`
- Modify: `AGENTS.md`
- Test: `src/test/java/com/vampireteeth/trading/JournalReplayerTest.java`

**Interfaces:**
- Consumes: Task 1's `MappedFile`, `open(long)`, rotator lifecycle.
- Produces:
  - `public void beginClose()` — clears `running`; spinning appender throws `IllegalStateException("Journal closed")`, spinning rotator exits.
  - `next`/`retired` plain fields accessed through static `VarHandle`s (`setRelease`, `getAcquire`, `getAndSet`); `ReentrantLock`/`Condition` removed; waits are `Thread.onSpinWait()`.
  - `close()` calls `beginClose()`, joins the rotator without a timeout, and is idempotent.
  - `open()` uses `StandardOpenOption.CREATE_NEW`.
  - `ZeroAllocationTradeLogger.shutDown()` calls `journaler.beginClose()` before `logDrainerRunner.close()`.

- [ ] **Step 1: Write the failing tests**

```java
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
                     new MemoryMappedFileJournaler(src, base, 80L, slowFactory)) {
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
        try (MemoryMappedFileJournaler journaler = new MemoryMappedFileJournaler(src, base, 80L)) {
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
        new MemoryMappedFileJournaler(src, base, 4096L, slowFactory).close();
    }

    assertThat(threads).hasSize(1).allMatch(thread -> !thread.isAlive());
}
```

Also strengthen the exact-fit test: open the journaler directly and assert
`journaler.getWriteOffset()` is `80L` after the two appends, before closing.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest.beginCloseWakesAnAppenderWaitingForTheNextFile' --rerun-tasks`
Expected: FAIL — `beginClose` does not exist (compile error).
Run: `./gradlew test --tests 'com.vampireteeth.trading.JournalReplayerTest.throwsWhenTheNextGenerationAlreadyExists' --rerun-tasks`
Expected: FAIL — `CREATE` opens the planted file, the appender completes normally.

- [ ] **Step 3: Implement the lock-free handoff and close ordering**

- Remove `ReentrantLock`/`Condition` and the two handoff conditions.
- Add static `VarHandle`s `NEXT`/`RETIRED` for the plain `next`/`retired` fields; publish with `setRelease`, consume with `getAndSet`, spin with `getAcquire` + `Thread.onSpinWait()`.
- `swapToNextFile()`: spin on `NEXT` checking `rotatorFailure` then `running`; then `RETIRED.setRelease(this, current)`, `current = target`, `writeOffset = 0`.
- Rotator: publish prepared with `NEXT.setRelease`; spin on `RETIRED` while `running`; close the retired file.
- `failRotation(Throwable)`: store `rotatorFailure`, `running = false`.
- `beginClose()`: `running = false`. `close()`: `beginClose()`, join the rotator in a loop (restore the interrupt flag afterwards), then close `next`/`retired`/`current` via `getAndSet`; null `current` so a second `close()` is a no-op.
- `open()`: `StandardOpenOption.CREATE_NEW`.
- `ZeroAllocationTradeLogger.shutDown()`: `journaler.beginClose();` before `logDrainerRunner.close();`.
- Update `AGENTS.md` architecture diagram/bullets that still say the journal wraps and overwrites, and the "park" wording to "spin".

- [ ] **Step 4: Run the full suite**

Run: `./gradlew clean build compileJmhJava --rerun-tasks`
Expected: BUILD SUCCESSFUL, 42 tests, 0 failures; `trading-journal.bin` mtime unchanged.

- [ ] **Step 5: Commit**

```bash
git add src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java src/main/java/com/vampireteeth/trading/ZeroAllocationTradeLogger.java src/test/java/com/vampireteeth/trading/JournalReplayerTest.java AGENTS.md
git commit -m "replace the journal rotation lock with lock-free handoff slots"
```

---

### Task 5: Final review fixes — publish-only `next`, padded handoff, backoff, closed guard

**Files:**
- Modify: `src/main/java/com/vampireteeth/trading/MemoryMappedFileJournaler.java`
- Modify: `src/main/java/com/vampireteeth/trading/JournalReplayer.java`
- Modify: `src/main/java/com/vampireteeth/trading/MatchingEngine.java` (javadoc)
- Modify: `AGENTS.md`, `.gitignore`, spec/plan
- Test: `src/test/java/com/vampireteeth/trading/JournalReplayerTest.java`

**Interfaces:**
- `Handoff` holder holds the two slots on a padded line, away from `writeOffset`.
- `NEXT` is publish-only: `NEXT.setRelease(handoff, prepared)` / `getAcquire(handoff)` compared to `current`; the appender never clears it.
- `RETIRED` is written `setRelease` and taken `getAcquire` + `setRelease(null)`.
- `appendMessage` throws `IllegalStateException("Journal closed")` (or the rotation failure) when `!running`; `close()` must not race appends, is idempotent, and rethrows a failed unmap.
- Rotator spins 1024 iterations on `retired`, then `LockSupport.parkNanos(1)`.
- `close()` closes each distinct file once (`next` normally equals `current` now).
- `replayAll(base)` scans the directory for the roll instead of stopping at a missing generation.
- Constructor rejects a directory base path; `forceSync()` removed; `failRotation` best-effort closes `retired`.

- [x] Tests added (three RED before code): `rotationNeverRunsOnTheAppendThread`, `rejectsAppendsAfterClose`, `rejectsADirectoryAsTheJournalPath`, `replaysLaterGenerationsWhenAGenerationIsMissing`.
- [x] Implementation, docs, `.gitignore`.
- [x] Verify: `./gradlew clean build compileJmhJava --rerun-tasks` → BUILD SUCCESSFUL, 46 tests, 0 failures.
- [x] Commit `final review fixes: publish-only next, padded handoff, backoff, closed guard`.
