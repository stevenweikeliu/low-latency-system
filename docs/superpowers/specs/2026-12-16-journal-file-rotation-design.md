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

Two single-producer/single-consumer slots, `next` (prepared file waiting to become A) and
`retired` (A handed to the rotator), stored in plain fields and accessed through static
`VarHandle`s. No lock, no condition, no parking. The appender takes `next`; the rotator takes
`retired`. Each side spins with `Thread.onSpinWait()` only when its slot is empty.

```
appendMessage:
    if writeOffset + recordSize > capacity: swap()
    write header + payload into current.segment
    writeOffset += recordSize

swap() (writer thread):
    target = NEXT.getAndSet(this, null)
    while target == null:
        if rotatorFailure != null: throw IllegalStateException(cause = rotatorFailure)
        if !running: throw IllegalStateException(journal closed)
        Thread.onSpinWait(); target = NEXT.getAndSet(this, null)
    RETIRED.setRelease(this, current)
    current = target
    writeOffset = 0
    (no I/O, no map, no unmap)

rotator loop:
    prepared = open(nextGeneration++)
    if !running: close(prepared); return
    NEXT.setRelease(this, prepared)
    old = RETIRED.getAcquire(this)
    while old == null:
        if !running: return          // close() finishes the slot after join
        Thread.onSpinWait(); old = RETIRED.getAcquire(this)
    old = RETIRED.getAndSet(this, null)
    old.force(); old.unmap(); old.channel.close()
    repeat
```

`running` and `rotatorFailure` are `volatile`; both spinner loops poll them, which replaces
condition signalling and gives the same fail-fast/close behaviour. Ownership is strict: `NEXT`
has one producer (rotator) and one consumer (appender); `RETIRED` has one producer (appender)
and one consumer (rotator), so no CAS loop and no file can be closed while the other side may
still use it.

The rotator's first iteration prepares B at construction time, so a normal run has B ready long
before A fills. After a swap the rotator closes the old file *then* prepares the next one, as
specified.

### Backpressure

`swap()` spins (with `Thread.onSpinWait()`) until B is published. The drain thread therefore
stops draining, the Agrona ring fills, and `ZeroAllocationTradeLogger.tryClaim` starts returning
`false` on the matching thread, incrementing `droppedLogCount`. That is the existing
drop-on-overflow behaviour, now triggered by rotation instead of blocking the matching thread.
The wait is unbounded while `running`; a rotator failure throws instead of spinning forever.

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
  ("Journal closed") and the spinning rotator exits. `ZeroAllocationTradeLogger.shutDown()`
  calls it *before* closing the drain runner, so a spinning appender cannot deadlock shutdown.
- `close()` calls `beginClose()`, joins the rotator without a timeout (its remaining work is at
  most one force/unmap/close and it no longer waits on `retired`), then force-closes any file
  still in `current`, `next`, or `retired`. It is idempotent.
- `forceSync()` continues to force only the current file; the rotator forces a file before
  closing it.

### Failure

If opening or closing a file fails, the rotator records the throwable and clears `running`. The
next `swap()` throws `IllegalStateException`; the drain agent's existing `onError` swallows it,
matching today's behaviour. Failed rotation must never silently write into a closed or wrong
mapping.

## Tests (written first)

1. `preparesTheNextFileOnStart` — constructing the journaler produces `<base>.1` without any
   append.
2. `preparesTheFollowingFileAfterASwap` — with a two-record capacity, the third append swaps,
   and `<base>.2` appears shortly after.
3. `writesAcrossMultipleSwapsUnderBackpressure` — five records at two records per file; replay
   yields bytes in order from three generations. This exercises the spin: the fifth append needs
   a file the rotator is still preparing.
4. `closeStopsTheRotator` — with a tracking `ThreadFactory`, no rotator thread is alive after
   `close()`, and the last file replays fully.
5. `beginCloseWakesAnAppenderWaitingForTheNextFile` — with a deliberately slow rotator, a
   spinning append throws `IllegalStateException` ("Journal closed") once `beginClose()` runs.
6. `throwsWhenTheNextGenerationAlreadyExists` — a regular file planted at the next generation
   makes the rotator fail; the overflowing append throws instead of writing into that file.
7. `closeWaitsForARotatorThatIsStillFinishing` — a rotator delayed past the old 2s bound is
   joined, so `close()` never returns with a live rotator.
8. Existing rotation/replay tests stay green; opening the journaler in each of them now also
   creates the trailing generation.

## Left to the builder

- Wording of failure messages.
- Test polling helper for "rotator has prepared the next file".

