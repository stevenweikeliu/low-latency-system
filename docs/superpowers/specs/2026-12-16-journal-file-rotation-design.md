# Journal rotation without I/O on the append path

Status: proposed (awaiting approval)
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

Two guarded slots, `next` (prepared file waiting to become A) and `retired` (A handed to the
rotator), plus two conditions on one `ReentrantLock` in `MemoryMappedFileJournaler`. The reset
mode is not touched by appends; only a swap takes the lock, once per file.

```
appendMessage:
    if writeOffset + recordSize > capacity: swap()
    write header + payload into current.segment
    writeOffset += recordSize

swap() (writer thread):
    lock
    while next == null and no failure and running: park on nextReady
    if failure: throw IllegalStateException (cause = rotator failure)
    if !running: throw IllegalStateException (journal closed)
    retired  = current
    current  = next; next = null
    writeOffset = 0
    signal retiredReady
    unlock
    (no I/O, no map, no unmap)

rotator loop:
    prepared = open(nextGeneration++)
    lock; publish prepared as next; signal nextReady; unlock
    lock; while retired == null and running: park on retiredReady
    old = retired; retired = null; unlock
    old.force(); old.unmap(); old.channel.close()
    repeat
```

The rotator's first iteration prepares B at construction time, so a normal run has B ready long
before A fills. After a swap the rotator closes the old file *then* prepares the next one, as
specified.

### Backpressure

`swap()` parks (does not busy-spin) until B is published. The drain thread therefore stops
draining, the Agrona ring fills, and `ZeroAllocationTradeLogger.tryClaim` starts returning
`false` on the matching thread, incrementing `droppedLogCount`. That is the existing
drop-on-overflow behaviour, now triggered by rotation instead of blocking the matching thread.
The wait is unbounded while `running`; a rotator failure throws instead of parking forever.

### Generations and naming

- On construction: scan the directory, start at `maxGeneration + 1` as A, and let the rotator
  create `maxGeneration + 2` as B.
- On each swap the rotator opens `previous + 1`, so generations stay contiguous.
- A run always leaves a pre-created trailing file that may be empty; replay already stops at a
  zero header, so it contributes no rows.
- Files are never reopened, appended to, or overwritten.

### Lifecycle and threading

- A 4-arg constructor takes a `ThreadFactory`; the 3-arg constructor uses a default daemon
  `journal-rotator-N` factory. `ZeroAllocationTradeLogger` passes its affinity factory, so the
  rotator gets its own pinned core alongside the Disruptor handlers and the drain agent.
- `close()` sets `running = false`, signals both conditions, joins the rotator (bounded,
  ~2s), then force-closes any file still in `current`, `next`, or `retired`.
- `forceSync()` continues to force only the current file; the rotator forces a file before
  closing it.

### Failure

If opening or closing a file fails, the rotator records the throwable, signals `nextReady`, and
exits. The next `swap()` throws `IllegalStateException`; the drain agent's existing `onError`
swallows it, matching today's behaviour. Failed rotation must never silently write into a
closed or wrong mapping.

## Tests (written first)

1. `preparesTheNextFileOnStart` — constructing the journaler produces `<base>.1` without any
   append.
2. `preparesTheFollowingFileAfterASwap` — with a two-record capacity, the third append swaps,
   and `<base>.2` appears shortly after.
3. `writesAcrossMultipleSwapsUnderBackpressure` — five records at two records per file; replay
   yields bytes in order from three generations. This exercises parking: the fifth append needs
   a file the rotator is still preparing.
4. `closeStopsTheRotator` — with a tracking `ThreadFactory`, no rotator thread is alive after
   `close()`, and the last file replays fully.
5. Existing rotation/replay tests stay green; opening the journaler in each of them now also
   creates the trailing generation.

## Left to the builder

- Exact join timeout and the wording of failure messages.
- Whether the rotator uses `ReentrantLock`/`Condition` or `LockSupport`; both are off the
  append path. `ReentrantLock` is the simpler one.
- Test polling helper for "rotator has prepared the next file".
