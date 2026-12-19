# Matching Engine — Agent Guide

## What this is

A single-JVM, single-threaded, price-time priority order matching engine written for latency
work, not for features.

- **Disruptor** (LMAX 4.0.0): the one ingress ring buffer. No other Disruptor.
- **Agrona** (2.6.1): off-heap `OneToOneRingBuffer` for the trade log, `Int2ObjectHashMap`,
  `IntArrayQueue`.
- **Java 25**: `java.lang.foreign.MemorySegment` / `Arena` for `OrderEvent` result slots and the
  memory-mapped journal; `PriceLevel` order slots use a heap primitive array.
- **net.openhft:affinity**: handler threads are pinned to distinct cores on one socket.
- Gradle (Kotlin DSL) + Shadow plugin for a fat JAR; JMH plugin for `src/jmh`.

No Spring, no gRPC, no Kafka. One ring in, one thread matches, side effects go out through a
non-blocking Agrona ring buffer plus an `EventHandler` hook.

---

## Build, run, test, benchmark

```bash
./gradlew shadowJar
java -cp build/libs/java-low-latency-0.0.1-SNAPSHOT.jar com.vampireteeth.trading.Main

./gradlew test          # JUnit 5 + AssertJ
./gradlew jmh           # all *Benchmark classes (AverageTime + SampleTime, ZGC, gc profile)
```

Build notes:

- `shadowJar` owns the unclassified `java-low-latency-0.0.1-SNAPSHOT.jar`; the plain `jar` is
  built as `...-thin.jar`. The two tasks must not share a path: when they did, `distZip`,
  `distTar` and `startScripts` consumed `shadowJar` output without declaring a dependency and
  `./gradlew build` failed Gradle's implicit-dependency validation. `distZip`/`installDist`
  ship the thin jar plus `lib/`; `shadowDistZip`/`installShadowDist` ship the fat jar.
- Tests and every `JavaExec` task automatically get the Agrona `--add-opens/--add-exports`
  flags from `build.gradle.kts`. Don't remove them; `UnsafeBuffer` / affinity need them.
- `Main.main()` takes **no arguments**. It publishes four sample orders, prints the result
  lines from the event handler plus `engine.getBook(0)` (which has no useful `toString`), and
  blocks on `System.in.read()`.
- `src/main/resources/application.properties` is a leftover (`spring.application.name`); nothing
  reads it.

---

## Architecture (what the code actually does)

```
publishOrder(...)  ──►  Order Ring (Disruptor, ProducerType.SINGLE, BusySpin)
                          │
                          ▼
                    OrderMatchingHandler            (matching thread, pinned core)
                      • mutates the book
                      • fills result slots in the pre-allocated OrderEvent
                          │
                ┌─────────┴──────────┐   Disruptor `then()` diamond: both run after matching
                ▼                    ▼
        TradeLoggingHandler     user EventHandler (e.g. Main / tests)
                │                    (observes the event only)
                ▼
        TradeLogger (ZeroAllocationTradeLogger)
                │  tryClaim/commit — never blocks the matching thread
                ▼
        Agrona OneToOneRingBuffer (1 MB, off-heap)
                │
                ▼
        LogDrainingAgent (AgentRunner on the affinity thread factory)
                │  memcpy each message
                ▼
        MemoryMappedFileJournaler → configured journal directory + file prefix (128 MB, mapped, rolls)
```

Important details:

- `MatchingEngine` is a thin facade: `OrderBooks` owns the symbol → book registry,
  `OrderMatcher` holds the matching rules, `TradeLoggingHandler` maps result slots to
  `TradeLogger` calls, and `MatchingPipeline` owns the Disruptor, its handler graph and
  start/stop.
- Both downstream handlers run **in parallel** against the same `OrderEvent`; the trade logger
  and your handler must not assume they see a stable event after the batch (see *Event reuse*).
- `TradeLoggingHandler` calls `logger.logExecution` / `logOrderNew` / `logSelfTradeRejected` /
  `logOrderCancelled` depending on `resultType(i)`.
- The journal uses `MemorySegment.copy` (memcpy) and only `force()`s on `close()` and when a
  generation is retired. There is no periodic fsync task. When the mapped file is full, a new
  generation is created instead; nothing is ever overwritten.
- The concrete trade output is `OrderEvent` result slots (and the binary journal).

---

## Implementation status

| Area | State |
|---|---|
| NEW order matching (limit, price-time, partial fills, multi-level walk) | Done |
| Trade price = resting order's price | Done |
| Self-trade prevention | Done — rejects the aggressor and cancels its residual |
| Price range rejection (`RESULT_PRICE_REJECTED`) | Done, but range is only the bitset index range |
| CANCEL | **Not implemented** — sets `RESULT_CANCELLED`, does not remove the order from the book |
| REPLACE | **Not implemented** — no-op fallthrough |
| Order lookup by `orderId` | Does not exist (no order index anywhere) |
| Rejection logging when the book is full | TODO — `insertNewOrder` failures are swallowed |
| Snapshots / WAL replay / restart | Not implemented |
| Market orders | Not implemented (limit price is always required) |
| Risk pipeline | Not implemented |

Known latent issues (fix when you touch the area, don't assume they're intended):

- `PriceLevel.addOrder` returns `false` when the 512-slot level is full; the book ignores the
  return value, so the order silently disappears.
- `ZeroAllocationOrderBook.bestBid()` returns `Long.MIN_VALUE` when empty while
  `bestAsk()` returns `Long.MAX_VALUE`; the matching loops rely on those sentinels.
- `OrderEvent.setExecutionResult` sets `remainingQty = quantity - filledQty` using the incoming
  order's **total** quantity and a single fill quantity, so it is wrong after the second fill
  of a multi-fill order. It also labels a fill `PARTIAL_EXECUTED` whenever
  `filledQty != totalQuantity`, and `TradeLoggingHandler` then logs a spurious `logOrderNew`
  for the residual.
- Results are capped at `MAX_RESULT_COUNT = 16` slots. The `set*Result` writers are not
  range-checked, so a 17th result writes past the memory segment and throws
  `IndexOutOfBoundsException` before `incResultCount()` can ignore the overflow.
- `OrderMatcher.handleBuy/handleSell` reload the best level via `bestAskLevel()` / `bestBidLevel()`
  only when `balanceQty == 0`; the update methods take an absolute head quantity, so the loop
  depends on that contract.

---

## Core types

### `MatchingEngine`

Facade over `OrderBooks` (symbolId → book registry), `MatchingPipeline` (Disruptor, ring,
handler graph, logger lifecycle) and a `RunningTracker`. `setUpOrderBook(symbolId, minPriceTick)`
creates a `ZeroAllocationOrderBook` through `OrderBooks`; calling it twice for the same symbol
is a no-op, and calling it while the engine is running throws
`CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING` (`start()` sets `running` true, `shutDown()` sets it
false).

- `OrderMatcher` — stateless rules: `match(book, event)` dispatches the action and runs the
  matching walk. Unit-tested directly without the Disruptor.
- `OrderBooks` — the `Int2ObjectHashMap<OrderBook>` registry plus the book factory.
- `TradeLoggingHandler` — top-level Disruptor handler mapping result slots to `TradeLogger`.
- `MatchingPipeline` — builds the Disruptor and the
  `handleEventsWith(matching).then(logging, user)` graph; owns `start()`/`shutDown()` including
  logger start/stop ordering.

Public API:

```java
engine.setUpOrderBook(0, OrderBook.ticks(195.00)).start();
long seq = engine.publishOrder(orderId, clientId, symbolId, priceTicks, qty, side, action);
OrderBook book = engine.getBook(0);
engine.shutDown();
```

`side`: `0 = BUY`, `1 = SELL`. `action`: `0 = NEW`, `1 = CANCEL`, `2 = REPLACE`.
`publishOrder` claims `ringBuffer.next()`, calls `event.reset()`, fills the fields, then
`publish(seq)` in a `finally`.

The matching switch is the only place order actions are interpreted
(`OrderMatcher.match` → `handleNew`).

### `OrderEvent`

One pre-allocated instance per ring slot, reused forever.

- Ingress fields: `orderId, clientId, symbolId, priceTicks, quantity, side, action, seq`.
- Results live in a single off-heap `MemorySegment` (`Arena.ofAuto()`), 16 slots × 64 bytes:
  `resultType` (int, offset 0), `failureReason` (byte, offset 4), `restingOrderId` (8),
  `restingOrderClientId` (16), `filledQty` (24), `executedPriceTicks` (32).
- `resultCount` counts committed slots; readers must check `i < resultCount()`.
- Result types: `FULLY_EXECUTED = 0`, `PARTIAL_EXECUTED = 1`, `NEW_ORDER = 2`,
  `PRICE_REJECTED = 3`, `CANCELLED = 4`, `SELF_TRADE_CANCELED = 0xFFFFFFFF`.
- `sellOrderId(i)` / `buyOrderId(i)` derive the pair from the aggressor's `side`.
- `isCancelled()` is true only when the **last** result is CANCELLED or SELF_TRADE_CANCELED.

**Event reuse:** an event is reset and refilled on the next publish. Handlers that need data
past `onEvent` must copy it out. (The tests enqueue the event object itself and only read it
after the loop, which is fragile but currently works.)

### `OrderBook` / `ZeroAllocationOrderBook`

`bestBid()` / `bestAsk()` plus `bestBidLevel()` / `bestAskLevel()` and per-level accessors for
the **head** order (`bestAskClientId/OrderId/OrderQuantity/PriceTicks`, same for bid) and
`updateBestAsk(qty)` / `updateBestBid(qty)` which set the head's absolute remaining quantity
and drop the level when it reaches 0. The cached best `PriceLevel` references make best-level
reads O(1); the matcher resolves a level once and walks its head directly.

Internals:

- `int[] bidLevelIndexByPrice`, `askLevelIndexByPrice`: direct `priceIndex` → level-pool index
  (`-1` when absent), replacing the old hash maps on the hot path. 2 MB per book.
- `bestBidPriceLevel`, `bestAskPriceLevel`: cached best levels, updated on new better levels and
  recomputed from the bitset when the best level empties.
- `BitSet3LevelIndexPriceBook`: 3-level bitmap for O(1) best-price discovery when the best level
  is removed. Index 0 is a valid best price.
- `PriceLevel[] levelPool` (4096 levels per side, 8192 total) plus `IntArrayQueue` free list.
- `priceIndex = (int) price - minPriceTick`; `bestPrice = index + minPriceTick`.
- Empty sides: `bestBid() = Long.MIN_VALUE`, `bestAsk() = Long.MAX_VALUE`.
- `priceRangeCheck` accepts `0 <= priceIndex < 262_144` (`4096 * 64`).
- `insertNewOrder(orderId, clientId, price, qty, seq, side)` — the `seq` argument is accepted
  but unused; FIFO comes purely from insertion order into the level. Throws the shared,
  stack-trace-free `OrderBook.PRICE_LEVEL_POOL_FULL` / `BID_PRICE_ARRAY_FULL` /
  `ASK_PRICE_ARRAY_FULL` singletons.

### `PriceLevel`

Per-price FIFO queue backed by one heap `long[]` of `512 × 3` longs: three longs per slot
(`orderId`, `qty`, `clientId`) in ring order. `head`/`tail` are indices masked with
`CAPACITY - 1` (power of two). Only the head order can be updated or removed
(`updateHeadQuantity`, `removeHead`). `totalVolume` is maintained by add/fill. Levels are
pooled and recycled with `reset(priceTicks)`.

There is no way to remove an arbitrary order from a level — this is why cancel needs new work.

### `BitSet3LevelIndexPriceBook`

Three bitmap levels (L0 `long[4096]`, L1 `long[64]`, L2 `long`) per side. Insert sets bits,
remove clears them and prunes empty parent bits. Best price = highest set bit (bids) or lowest
set bit (asks) via `numberOfLeadingZeros` / `numberOfTrailingZeros`. Max index `4096 * 64`.
Package-private; exercised directly by `BitSet3LevelIndexPriceBookTest`.

---

## Prices, symbols, sides

- Prices are **fixed-point longs in ticks**: `priceTicks = price × 10_000` (4 dp).
  `OrderBook.ticks(double)` is the only conversion helper — use it, never `double` in logic.
- `symbolId` is an `int`; books are looked up in an `Int2ObjectHashMap`, no strings on the
  hot path.
- `side`: `0 = BUY` (bids), `1 = SELL` (asks).
- Each book stores prices relative to a `minPriceTick` passed to `setUpOrderBook`, so the
  bitset index stays small.

---

## Matching rules (as implemented)

```
OrderMatchingHandler.onEvent(event):
  book = books.get(event.symbolId)          // throws ORDER_BOOK_NOT_FOUND
  OrderMatcher.match(book, event):
    switch action:
      0 NEW     -> priceRangeCheck ? match : RESULT_PRICE_REJECTED
      1 CANCEL  -> RESULT_CANCELLED (does NOT touch the book yet)
      2 REPLACE -> nothing

OrderMatcher.handleNew: BUY walks asks, SELL walks bids
  while remaining > 0 and bestOpposite crosses limit:
      if bestOppositeClientId == clientId:
          SELF_TRADE_CANCELED → aggressor residual is dropped (isCancelled())
      fill = min(remaining, headQty)
      update head level (absolute qty)
      emit execution at the RESTING price
      if head empty, reload the best level
  residual > 0 and not cancelled → insert at aggressor's limit price on its own side
                                 → RESULT_NEW_ORDER (failure is swallowed)
```

Domain invariants that must not regress:

- **Price-time priority**: better price first, then FIFO within a level.
- **Trade price is always the resting order's price.**
- A limit price is a **bound**, not a target: BUY 201.02 can fill at 200.02.
- The matching thread does **no I/O**, no allocation, no locks.

---

## Trade journal

`MessageLayout` defines a 4-byte record header (`short msgTypeId`, `short length`) and
8-byte-aligned records built on 64-byte "messages":

| type | id | fields (all 8-byte longs) | len |
|---|---|---|---|
| ORDER_EXECUTED | 1 | seq, orderId, price, quantity | 32 |
| SELF_TRADE_REJECT | 2 | seq, incomingOrderId, restingOrderId, clientId | 32 |
| ORDER_CANCELLED | 3 | seq, orderId, reason | 24 |
| ORDER_NEW | 4 | seq, orderId, price, quantity | 32 |

`MemoryMappedFileJournaler` is single-writer and appends 8-byte-aligned records to a 128 MB
`READ_WRITE` mapping. It is constructed with either a full base path or a log directory plus a
file prefix; the prefix is the exact base filename (`engine-a.bin` → `engine-a.bin`,
`engine-a.bin.1`, ...), and the directory must already exist. The source segment is passed to
`appendMessage`, so the journaler does not own the logger's ring buffer. Rotation is
double-buffered: the appender holds the current file **A**
while a rotator thread keeps **B**, the next generation (`<base>.1`, `.2`, ...), pre-opened and
mapped. When the next record does not fit, `appendMessage` makes B current, resets the offset
and hands A to the rotator; it never forces, unmaps, closes, opens or maps anything itself. The
rotator force-closes the retired A and then prepares the following file as the new B. The two
handoff slots (`next` and `retired`) live in a padded `Handoff` holder, so the appender's
per-record `writeOffset` line and the rotator's slots cannot false-share. `next` is publish-only:
the rotator writes it with `setRelease`, the appender reads it with `getAcquire` and compares it
with `current` — the appender never clears it, so there is no lock, no CAS and no RMW on the
append path. `retired` is written by the appender and taken by the rotator.

If B is not ready yet, `appendMessage` spins with `Thread.onSpinWait()` (unbounded while the
journal is open) — the drain thread stalls, the Agrona ring fills, and `tryClaim` drops are
counted; the matching thread never blocks. The rotator's own wait for `retired` spins briefly
then `LockSupport.parkNanos(1)`, so it does not hold a core between generations. A rotator
failure is recorded and the next swap throws `IllegalStateException` instead of spinning
forever (the drain agent's `onError` swallows it, as before). Generations are opened with
`CREATE_NEW`, so an existing file is never overwritten, and a directory at the base path is
rejected in the constructor.

On open the journaler scans the directory and starts at the next unused generation, so a restart
never appends to or clobbers an earlier run. All files are extended to the full capacity (sparse
where the filesystem allows), so the zero-filled tail of the newest file is the end marker. The
rotator runs on the `ThreadFactory` passed to `MemoryMappedFileJournaler`; `MatchingEngine` passes
its pipeline affinity factory to both the journaler and the logger, so the rotator gets its own
pinned core. `shutDown()` calls `journaler.beginClose()`
before stopping the drain agent, so a spinning appender cannot block shutdown; `close()` joins
the rotator without a timeout, then force-closes anything still mapped (a failed unmap is
rethrown after trying all files). `close()` is idempotent and must not be called while another
thread is appending. Each engine start (every `Main` run, every JMH trial) leaves a new
`logs/trading-journal.bin[.N]` by default; the JMH engine benchmark instead writes
`logs/trading-event.bin[.N]`. Old generations accumulate until you delete them
(`.gitignore` covers `trading-journal.bin*`, `trading-journal.csv`, and
`logs/trading-event.bin*`). A pre-existing file at the base path is treated as generation 0, so
the next run writes `.1` rather than overwriting it. The journaler requires its directory to
exist; the engine's default logger path creates `logs` first.

`MatchingEngine` has a constructor taking a `TradeLogger`; use it in tests to inject a
recording/no-op logger instead of letting the engine create the default 128 MB journal in the
working directory. Passing `null` constructs the default journaler (`logs/trading-journal.bin`)
on the pipeline's affinity factory and injects it into the default logger.

`ZeroAllocationTradeLogger` takes a `ThreadFactory` and an already-constructed
`MemoryMappedFileJournaler`; it does not create the journaler itself and owns it, closing it in
`shutDown()`. The logger encodes on the matching thread with `tryClaim`/`commit` and counts
drops in `droppedLogCount` (`getDroppedLogCount()`). The drain agent runs `read(handler, 64)`
in a `BusySpinIdleStrategy` `AgentRunner` started via `start()`. `shutDown()` calls
`journaler.beginClose()`, closes the runner, then closes the journaler.

`JournalReplayer` maps an existing journal `READ_ONLY` and prints one CSV row per record to an
`Appendable` (`main` uses stdout):

```
type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode
ORDER_EXECUTED,11,1001,2000200,75,,,
ORDER_CANCELLED,31,7001,,,,,3
```

Columns that do not apply to a record type are empty (a self-trade puts the incoming id in
`orderId`). Replay stops at the first zero header (the zero-filled tail of the preallocated
file) and throws `IOException` on an unknown type, a payload length that does not match the
type, or a record that runs past EOF. `replay(Path)` reads one file; `replayAll(Path)` reads a
whole roll in generation order (base, `.1`, `.2`, ...) by scanning the directory for that roll's
files, so a deleted generation does not hide later ones. Given a directory, `replayAll` picks
up only journal-looking files (`*.bin` or `<name>.<n>`) and sorts them by base name, then numeric
generation — lexical order would put `.10` before `.2`. Run it with
`java -cp build/libs/java-low-latency-0.0.1-SNAPSHOT.jar com.vampireteeth.trading.JournalReplayer logs/trading-journal.bin`.

---

## Tests

- `MatchingEngineTest` — drives the real engine end to end: starts it, publishes orders,
  `Thread.sleep(50)`, inspects collected results and `engine.getBook(0)`. Covers resting,
  crossing both directions, partial fills on both sides, the running setup guard, and two
  self-trade cases.
  Injects a `RecordingLogger` so the suite never writes `logs/trading-journal.bin`. Note each
  `ZeroAllocationOrderBook` preallocates roughly 96 MB of heap arrays for `PriceLevel` slots,
  so avoid creating multiple engines unnecessarily in a test. The handler callback stores
  `OrderEvent` references in an `ArrayDeque`; keep that in mind before asserting on later events.
- `OrderMatcherTest` — direct matching-rule tests against a real `ZeroAllocationOrderBook` and
  an `OrderEvent` with no Disruptor or sleeps: resting, crossing both directions, partial fills,
  self-trade, price rejection, multi-level walk, FIFO, and the cancel result stub.
- `TradeLoggingHandlerTest` — result-slot → `TradeLogger` mapping for every result type.
- `OrderBooksTest` — registry create/idempotent setup/lookup with a stub book factory.
- `PriceLevelTest` — FIFO order, head reads/updates, wrap-around, capacity rejection, and
  reset/reuse behavior of the per-price level.
- `MatchingPipelineTest` — matching-before-handlers routing, result propagation to the logger,
  and logger start/stop through the pipeline.
- `ZeroAllocationOrderBookTest` — best-level cache reads, `bestBidLevel()` / `bestAskLevel()`,
  price-index-0 visibility, same-price level reuse, best-level fallback, and partial fills.
- `BitSet3LevelIndexPriceBookTest` — direct bitmap insert/remove/best-price tests, including
  price index 0 as the best bid/ask.
- `JournalReplayerTest` — fixtures are written through the real `MemoryMappedFileJournaler`, so
  header/alignment come from production code; asserts the exact CSV for each record type, the
  multi-record stride, roll-on-overflow into `<base>.1`, whole-roll replay, new-file-per-open,
  numeric (not lexical) generation ordering, directory filtering, replay across a deleted
  generation, and the `IOException` cases. Rotation tests cover the pre-created next file,
  spinning when it is late (slow rotator factory), the never-started rotator proving no
  rotation I/O happens in `appendMessage`, multiple swaps, exact-fit boundaries, stopping the
  rotator on close, the closed guard, a directory base path, fail-fast on a rotator error,
  configured directory/prefix naming and validation, and the provided thread factory.
  `replaysRecordsWrittenByTheProductionTradeLogger` drives
  `ZeroAllocationTradeLogger` with an injected `MemoryMappedFileJournaler` end to end so writer
  and reader field order are checked against
  each other.

When adding matching behaviour (cancel, replace, rejects), add rule tests in `OrderMatcherTest`
and an end-to-end test in `MatchingEngineTest`; the book API alone cannot express them.

---

## Conventions for agents

- Keep the matching path allocation-free and lock-free. Pre-allocated events and pooled
  levels with primitive fields, heap arrays, or off-heap segments — never per-order allocation.
- Never add I/O, logging-to-console, or blocking calls to `OrderMatchingHandler`/`OrderMatcher`.
- Never use `double` for prices or `String` for symbols in the hot path.
- Respect the "shared singleton exception with `fillInStackTrace` disabled" pattern for
  expected rejections — use `StacklessExceptions.illegalState` /
  `StacklessExceptions.illegalArgument` to avoid allocating exceptions or stack traces per order.
- If you add a book operation (e.g. cancel/replace), add it to the `OrderBook` interface and
  its only implementation, `ZeroAllocationOrderBook`.
- A cancel/replace implementation needs a new order index (`Long2LongHashMap orderId →
  encoded price/side/slot`) and a way to remove non-head orders from `PriceLevel`; today's
  ring buffer of slots only supports head removal.
- Run `./gradlew test` after changes; the engine tests depend on the Disruptor pipeline, so
  they need the JVM args already configured in `build.gradle.kts`.
