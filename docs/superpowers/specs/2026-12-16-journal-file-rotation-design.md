# Journal rotation without I/O on the append path

Status: approved and implemented
Date: 2026-12-16

## Intent

The trade journal currently rolls inside `appendMessage`: when the mapped file is full it
forces, unmaps, closes, opens and maps the next file on the drain thread. Rotation should move
off the append path. Two files are mapped at any time — **A** (current) and **B** (next). A
rotator thread prepares B in the background; when A fills, the appender swaps to B and signals
the rotator, which force-closes A and prepares the following B.

## Goals

- `appendMessage` stays a bounds check, a rare swap, and a memcpy.
- All rotation I/O (`force`, unmap, close, open, map) runs on the rotator thread.
- No lost or duplicated records; replay order stays generation order.
- If B is not ready, the appender **backpressures** instead of doing I/O or dropping the record.
- The matching thread never blocks: backpressure is confined to the drain thread.

## Non-goals

- Retention limits, deleting old generations, or an index/manifest.
- Changing the record format, record sizes, or CSV columns.
- Changing `LogDrainingAgent`'s error handling.

## Approaches considered

1. **Synchronous roll in `appendMessage` (today).** Simple, but `force`/unmap/close/open/map
   land on the drain thread exactly when it is behind. Rejected.
2. **Pre-open a pool of N files.** The appender only ever needs one spare; more files mean more
   mappings and two-file knowledge without a benefit. Rejected.
3. **Double buffer (A/B) plus a rotator thread.** Chosen.

## Design

### Handoff

Two single-producer/single-consumer slots, `next` (prepared file waiting to become A) and
`retired` (A handed to the rotator), stored in a dedicated padded `Handoff` holder and accessed
through static `VarHandle`s. No lock, no condition, no RMW on the append path. The holder keeps
the handoff line away from the appender's per-record `writeOffset` line. `next` is publish-only:
the rotator writes it with `setRelease`, the appender reads it with `getAcquire`; the appender
never clears it. `retired` is written by the appender with `setRelease` and taken by the rotator
with `getAcquire` + `setRelease(null)`.

```
appendMessage:
    if !running: throw closedOrFailed()
    if writeOffset + recordSize > capacity: swap()
    write header + payload into current.segment
    writeOffset += recordSize

swap() (writer thread):
    target = NEXT.getAcquire()
    while target == null || target == current:
        if !running: throw closedOrFailed()    // rotator failure cause if one is recorded
        Thread.onSpinWait(); target = NEXT.getAcquire()
    RETIRED.setRelease(current)
    current = target
    writeOffset = 0
    (no I/O, no map, no unmap)

rotator loop:
    prepared = open(nextGeneration++)
    if !running: close(prepared); return
    NEXT.setRelease(prepared)
    old = RETIRED.getAcquire()
    while old == null:
        if !running: return          // close() finishes the slots after join
        spin 1024 times, then parkNanos(1) each iteration
        old = RETIRED.getAcquire()
    RETIRED.setRelease(null); old.force(); old.unmap(); old.channel.close()
    repeat
```

`next` holding `current` means no newer file has been published yet; that is why the appender
needs neither a clear nor a CAS. `running` and `rotatorFailure` are `volatile`; both loops poll
them, which replaces condition signalling and gives the same fail-fast/close behaviour.
Ownership is strict: `NEXT` has one producer (rotator) and one consumer (appender); `RETIRED`
has one producer (appender) and one consumer (rotator), and the rotator publishes `next` only
after consuming the previous `retired`, so no file can be closed while the other side may still
use it.

The rotator's first iteration prepares B at construction time, so a normal run has B ready long
before A fills. After a swap the rotator closes the old file *then* prepares the next one, as
specified.

### Backpressure

`swap()` spins (with `Thread.onSpinWait()`) until B is published. The drain thread therefore
stops draining, the Agrona ring fills, and `ZeroAllocationTradeLogger.tryClaim` starts returning
`false` on the matching thread, incrementing `droppedLogCount`. That is the existing
drop-on-overflow behaviour, now triggered by rotation instead of blocking the matching thread.
The wait is unbounded while `running`; a rotator failure throws instead of spinning forever.
The rotator's own wait for `retired` spins briefly then `LockSupport.parkNanos(1)`, because that
wait is as long as a file fill and must not peg a pinned core.

### Generations and naming

- On construction: scan the directory, start at `maxGeneration + 1` as A, and let the rotator
  create `maxGeneration + 2` as B.
- On each swap the rotator opens `previous + 1`, so generations stay contiguous.
- Files are opened with `CREATE_NEW`, so a generation that already exists fails rather than
  being overwritten. A collision (two engines starting in one directory) becomes a rotator
  failure and the next append throws.
- A run always leaves a pre-created trailing file that may be empty; replay already stops at a
  zero header, so it contributes no rows.
- Files are never reopened, appended to, or overwritten.

### Lifecycle and threading

- A 4-arg constructor takes a `ThreadFactory`; the 3-arg constructor uses a default daemon
  `journal-rotator-N` factory. `ZeroAllocationTradeLogger` passes its affinity factory, so the
  rotator gets its own pinned core alongside the Disruptor handlers and the drain agent.
- `beginClose()` sets `running = false`; the spinning appender throws `IllegalStateException`
  ("Journal closed") and the waiting rotator exits. `ZeroAllocationTradeLogger.shutDown()`
  calls it *before* closing the drain runner, so a spinning appender cannot deadlock shutdown.
- `close()` calls `beginClose()`, joins the rotator without a timeout (its remaining work is at
  most one force/unmap/close and it no longer waits on `retired`; the wait can still block on a
  stalled filesystem), then force-closes any file still in `current`, `next`, or `retired`,
  each once. It is idempotent, must not be called while another thread appends, and rethrows a
  failed unmap after attempting every file rather than swallowing it.
- A directory passed as the base path is rejected in the constructor.
- The rotator forces a file before closing it; there is no public `forceSync()`.

### Failure

If opening or closing a file fails, the rotator records the throwable and clears `running`. The
next `swap()` throws `IllegalStateException`; the drain agent's existing `onError` swallows it,
matching today's behaviour. Failed rotation must never silently write into a closed or wrong
mapping.

## Tests

1. `preparesTheNextFileOnStart` — constructing the journaler produces `<base>.1` without any
   append.
2. `writesAcrossMultipleSwapsWhileTheRotatorCatchesUp` — five records at two records per file;
   replay yields rows in order from three generations.
3. `backpressuresWhenTheNextFileIsNotReadyYet` — a late rotator blocks the append (spins), never
   fails, and replay is complete.
4. `rotationNeverRunsOnTheAppendThread` — a `ThreadFactory` whose thread never starts: the third
   append is still blocked and `<base>.1` does not exist. This pins "no rotation I/O on append".
5. `closeStopsTheRotator` — with a tracking `ThreadFactory`, no rotator thread is alive after
   `close()`, and the last file replays fully.
6. `beginCloseWakesAnAppenderWaitingForTheNextFile` — with a deliberately slow rotator, a
   spinning append throws `IllegalStateException` ("Journal closed") once `beginClose()` runs.
7. `throwsWhenTheNextGenerationAlreadyExists` / `throwsInsteadOfParkingForeverWhenTheRotatorCannotPrepareTheNextFile`
   — a planted file or directory at the next generation makes the rotator fail; the overflowing
   append throws instead of writing into it.
8. `closeWaitsForARotatorThatIsStillFinishing` — a rotator delayed past 2 s is joined, so
   `close()` never returns with a live rotator.
9. `doesNotSwapWhenTheLastRecordFitsExactly` — asserts `getWriteOffset() == capacity`.
10. `rejectsAppendsAfterClose` — append and a second `close()` after `close()` throw
    `IllegalStateException` / are a no-op.
11. `rejectsADirectoryAsTheJournalPath`, `replaysLaterGenerationsWhenAGenerationIsMissing` —
    directory base path is rejected; a deleted empty generation does not hide later ones.
12. Existing rotation/replay tests stay green; opening the journaler in each of them now also
    creates the trailing generation.

## Left to the builder

- Wording of failure messages.
- Test polling helper for "rotator has prepared the next file".

