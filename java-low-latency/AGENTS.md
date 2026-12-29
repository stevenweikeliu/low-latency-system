# Matching Engine — Agent Guide

## What this is

A single-JVM, single-threaded, price-time priority order matching engine written for latency
work, not for features.

- **Disruptor** (LMAX 4.0.0): the one ingress ring buffer. No other Disruptor.
- **Agrona** (2.6.1): off-heap `OneToOneRingBuffer` for the trade log, `Int2ObjectHashMap`,
  `IntArrayQueue`, `Long2LongHashMap`.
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
./gradlew jmh           # all *Benchmark classes (AverageTime + SampleTime, ZGC, gc + jfr)
./gradlew jmh -PjmhInclude=ZeroAllocationOrderBookBenchmark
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
- The JMH config runs `AverageTime` + `SampleTime` with ZGC and GC/JFR profilers. Use
  `-PjmhInclude=<regex>` to run a subset. The old `stack` profiler was removed because its
  periodic thread dumps dominated allocation/JFR samples.
- `MarketOrderBenchmark` is a matcher-level JMH benchmark for `OrderType.MARKET`: single-ask
  and ten-level sweeps, partial fill + terminal cancel, empty-book cancel, result-cap last-slot
  cancel, and a crossing-limit baseline. It preloads resting sell liquidity in
  `@Setup(Level.Invocation)` because market orders never rest. Run it with
  `./gradlew jmh -PjmhInclude=MarketOrderBenchmark`.

---

## Architecture (what the code actually does)

```
publishOrder(...)  ──►  Order Ring (Disruptor, ProducerType.SINGLE, BusySpin)
                          │
                          ▼
                    OrderMatchingHandler            (matching thread, pinned core)
                      • OrderEventProcessor.process(book, event)
                      │    NEW    → OrderMatcher
                      │    CANCEL → OrderCanceller
                      │    MODIFY → OrderModifier (uses OrderMatcher for replacements)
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
  `OrderEventProcessor` dispatches actions, `OrderMatcher` holds matching rules,
  `OrderCanceller`/`OrderModifier` own cancel/modify, `TradeLoggingHandler` maps result slots
  to `TradeLogger` calls, and `MatchingPipeline` owns the Disruptor, handler graph and
  start/stop.
- When no user `EventHandler` is supplied, `MatchingPipeline` omits the user stage entirely
  instead of attaching a no-op pinned spinner.
- Both downstream handlers run **in parallel** against the same `OrderEvent`; the trade logger
  and your handler must not assume they see a stable event after the batch (see *Event reuse*).
- `TradeLoggingHandler` logs executions (`FULLY_EXECUTED`/`PARTIAL_EXECUTED`), new resting
  orders, modified orders, self-trade rejections, and cancelled/price-rejected orders
  (`RESULT_PRICE_REJECTED` and `RESULT_CANCELLED` both go to `logOrderCancelled`).
  `RESULT_REJECTED` is event-only and is not journaled.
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
| Price range rejection (`RESULT_PRICE_REJECTED`) | Done — overflow-safe long-range check against the bitset index range |
| CANCEL | Done — removes head/interior/tail orders by `orderId` via the order index |
| MODIFY | Done — lower qty in place; higher qty updates and moves to tail; price/side change cancels and rematches |
| Order lookup by `orderId` | Done — `Long2LongHashMap` in `ZeroAllocationOrderBook`, packed location accessors |
| Duplicate NEW rejection | Done — `RESULT_REJECTED` with `DUPLICATE_ORDER_ID` before matching |
| Level-full / book-full rejection | Done — `insertNewOrder` returns `false` or throws singleton; matcher emits `RESULT_REJECTED` |
| Result-cap handling | Done — matching stops before a mutation that cannot be recorded; no unrecorded residual |
| Rejection logging when the book is full | Event result only (`RESULT_REJECTED` is not journaled) |
| Snapshots / WAL replay / restart | Not implemented (the journal has a read-only `JournalReplayer`) |
| Market orders | Done — `OrderType.MARKET` sweeps the opposite side with an unbounded effective limit, never rests, and emits a terminal `RESULT_CANCELLED(MARKET_ORDER_UNFILLED)` for any remainder |
| Risk pipeline | Not implemented |

---

## Core types

### `MatchingEngine`

Facade over `OrderBooks` (symbolId → book registry), `MatchingPipeline` (Disruptor, ring,
handler graph, logger lifecycle) and a `RunningTracker`. `setUpOrderBook(symbolId, minPriceTick)`
creates a `ZeroAllocationOrderBook` through `OrderBooks`; calling it twice for the same symbol
is a no-op, and calling it while the engine is running throws
`CANNOT_SET_UP_ORDER_BOOK_WHEN_RUNNING` (`start()` sets `running` true, `shutDown()` sets it
false).

Public API:

```java
engine.setUpOrderBook(0, OrderBook.ticks(195.00)).start();
long seq = engine.publishOrder(orderId, clientId, symbolId, priceTicks, qty, side, action);
long marketSeq = engine.publishMarketOrder(orderId, clientId, symbolId, qty, side);
// generalized overload:
long seq2 = engine.publishOrder(orderId, clientId, symbolId, priceTicks, qty, side, action, orderType);
OrderBook book = engine.getBook(0);
engine.shutDown();
```

`side`: `0 = BUY`, `1 = SELL`. `action`: `0 = NEW`, `1 = CANCEL`, `2 = MODIFY`.
`orderType`: `OrderType.LIMIT = 0`, `OrderType.MARKET = 1`.
`publishOrder(...)` and `publishMarketOrder(...)` claim `ringBuffer.next()`, call
`event.reset()`, fill the fields (including `orderType`), then `publish(seq)` in a `finally`.

### `OrderEventProcessor` / `OrderMatcher` / `OrderCanceller` / `OrderModifier`

All four package-private classes live in `OrderEventProcessor.java`.

- `OrderEventProcessor` — the only action switch: `NEW → matchNew`, `CANCEL → cancel`,
  `MODIFY → modify`; unknown actions are ignored.
- `OrderMatcher` — stateless matching walk for NEW orders and replacement matching. Uses three
  stages: validation (supported order type, positive quantity, limit price range only for
  `LIMIT`, duplicate-order pre-check), sweep with one effective limit price (`Long.MAX_VALUE`
  for market buys / `Long.MIN_VALUE` for market sells), and remainder handling (`LIMIT` rests;
  `MARKET` never rests and emits a terminal cancel). Handles self-trade prevention, fills, and
  result-cap stop, reserving one slot for the market terminal cancel.
- `OrderCanceller` — cancels by `orderId`, emits `RESULT_CANCELLED` or rejected
  `ORDER_NOT_FOUND`.
- `OrderModifier` — accepts only `OrderType.LIMIT` (other types reject
  `UNSUPPORTED_ORDER_TYPE` before any book mutation); validates the existing order, quantity and
  price range; same-price decrease updates in place (`RESULT_MODIFIED`); same-price increase
  updates quantity and moves to tail then emits `RESULT_CANCELLED` + `RESULT_NEW_ORDER` without
  matching; equal quantity rejects `INVALID_QUANTITY`; price/side change cancels via
  `cancelOrderAt`, emits `RESULT_CANCELLED`, then runs replacement matching for the requested
  quantity. `OrderCanceller` ignores `orderType` (cancel addresses resting ids by id).

### `OrderEvent`

One pre-allocated instance per ring slot, reused forever.

- Ingress fields: `orderId, clientId, symbolId, priceTicks, quantity, side, action, orderType,
  seq` (`OrderType` constants: `LIMIT = 0`, `MARKET = 1`; `reset()` defaults to `LIMIT`).
- Results live in a single off-heap `MemorySegment` (`Arena.ofAuto()`), 16 slots × 64 bytes:
  `resultType` (int, offset 0), `failureReason` (byte, offset 4), `restingOrderId` (8),
  `restingOrderClientId` (16), `filledQty` (24), `executedPriceTicks` (32).
- `resultCount` counts committed slots; readers must check `i < resultCount()`.
- Result types: `FULLY_EXECUTED = 0`, `PARTIAL_EXECUTED = 1`, `NEW_ORDER = 2`,
  `PRICE_REJECTED = 3`, `CANCELLED = 4`, `MODIFIED = 5`, `REJECTED = 6`,
  `SELF_TRADE_CANCELED = 0xFFFFFFFF`.
- Rejection reasons: `ORDER_NOT_FOUND = 1`, `INVALID_QUANTITY = 2`,
  `PRICE_OUT_OF_RANGE = 3`, `DUPLICATE_ORDER_ID = 4`, `PRICE_LEVEL_FULL = 5`,
  `BOOK_FULL = 6`, `UNSUPPORTED_ORDER_TYPE = 7`, `MARKET_ORDER_UNFILLED = 8`.
- `sellOrderId(i)` / `buyOrderId(i)` derive the pair from the aggressor's `side`.
- `isCancelled()` is true only when the **last** result is CANCELLED or SELF_TRADE_CANCELED.
- `remainingQty` is updated by execution results,
  `setNewOrderResult`/`setModifiedResult`, and `setCancelledResult(byte reason, long remaining)`
  (the terminal market-unfilled cancel writer).
- **Result cap (`MAX_RESULT_COUNT = 16`):** all writers range-check and ignore overflow, and
  `hasResultCapacity()` / `hasResultCapacity(int reservedSlots)` let the matcher stop **before**
  mutating the book for a fill/result that cannot be recorded. A residual is only inserted if a
  result slot is available. Market orders reserve one slot for their terminal cancel; the last
  remaining slot may only be used to fully complete the order, for a self-trade result, or for
  the terminal cancel.

**Event reuse:** an event is reset and refilled on the next publish. `reset()` clears ingress
fields and `resultCount` but does not zero the off-heap result segment, so every result writer
must initialize every field its consumers read (e.g. price rejection clears `failureReason`
and self-trade writes both resting id fields). Handlers that need data past `onEvent` must copy
it out. (The tests enqueue the event object itself and only read it after the loop, which is
fragile but currently works.)

### `OrderBook` / `ZeroAllocationOrderBook`

`bestBid()` / `bestAsk()` plus `bestBidLevel()` / `bestAskLevel()` and per-level accessors for
the **head** order (`bestAskClientId/OrderId/OrderQuantity/PriceTicks`, same for bid) and
`updateBestAsk(qty)` / `updateBestBid(qty)` which set the head's absolute remaining quantity,
remove the order-index entry and drop the level when it reaches 0. The cached best
`PriceLevel` references make best-level reads O(1); the matcher resolves a level once and walks
its head directly.

`insertNewOrder(orderId, clientId, price, qty, seq, side)` returns `boolean`:
`true` when inserted, `false` when the `orderId` is already active (rollback removes the
tentative level insertion) or the target price level's 512-slot list is full. A new price
level is registered only after its slot is allocated, so a failed insert does not leave an
empty pooled level. Throws the shared, stack-trace-free `OrderBook.PRICE_LEVEL_POOL_FULL` /
`BID_PRICE_ARRAY_FULL` / `ASK_PRICE_ARRAY_FULL` singletons when a full book cannot allocate a
level. The per-side level-count check runs **before** `levelPool.acquire()` so a rejected level
does not leak a pool index.

Other APIs:

- `findOrder(orderId)` returns an opaque packed location or `-1`; accessors
  `orderPrice/orderSide/orderQuantity` decode it.
- `updateOrderQuantity(location, newQuantity)` updates in place without changing priority/index.
- `moveOrderToTail(location)` relinks within the level without changing location/index.
- `cancelOrder(orderId)` removes by id in one index probe; `cancelOrderAt(orderId, location)`
  removes only if the index still maps that id to that location (stale-safe for modifier).
- `priceRangeCheck(price, side)` and internal `priceIndex(price)` use the same overflow-safe
  long arithmetic: `price >= minPriceTick` and `0 <= price - minPriceTick < 262_144`.

Internals:

- `int[] bidLevelIndexByPrice`, `askLevelIndexByPrice`: direct `priceIndex` → level-pool index
  (`-1` when absent). 2 MB per book (262_144 ints each).
- `bestBidPriceLevel`, `bestAskPriceLevel`: cached best levels, updated on new better levels and
  recomputed from the bitset when the best level empties.
- `BitSet3LevelIndexPriceBook`: 3-level bitmap for O(1) best-price discovery when the best level
  is removed. Index 0 is a valid best price.
- `PriceLevelPool`: 8192 preallocated `PriceLevel`s (`MAX_PRICE_LEVELS * 2`), acquired/released
  through `IntArrayQueue` free indexes. Each book preallocates roughly 128 MB of heap arrays.
- `Long2LongHashMap orderIndex`: `orderId → packed location`, initial capacity 4096, load factor
  0.65, missing value `-1`. Rare rehash allocation is accepted; cancel/modify require the index.
- Packed location layout is derived from `PriceLevel.CAPACITY` and `LEVEL_POOL_CAPACITY`:
  slot bits, level bits, then side bit; the static initializer validates powers of two and
  non-negative-long fit. Locations are memory-only.
- Empty sides: `bestBid() = Long.MIN_VALUE`, `bestAsk() = Long.MAX_VALUE`.

### `PriceLevel`

Fixed-capacity (512) FIFO queue at one price point, owning its intrusive doubly linked storage
directly (no separate list class). Slots live in a heap `long[]` with four words per slot
(`orderId`, `qty`, `clientId`, packed prev/next links; `-1` is null). Removed slots go on a
free list; append, arbitrary remove, quantity update and move-to-tail are O(1); `reset(priceTicks)`
clears in O(1). `totalVolume` is maintained by add/update/remove.

API: `addOrder`/`addOrderSlot` append to the tail; `updateHeadQuantity(qty)` reduces or removes
the head and returns the affected head order id; `removeHead` dequeues when non-empty;
`removeSlot`/`orderIdAt`/`quantityAt`/`clientIdAt` support cancel/modify; `peekHeadOrderId/
Quantity/ClientId` return `-1` when empty. Levels are pooled and recycled; `setPriceTicks`
updates price on an already-reset reused level.

### `PriceLevelPool`

Fixed-capacity, allocation-free-after-construction pool of `PriceLevel`s. `acquire()` returns
a free index or `-1`; `release(index)` resets the level to price `0`/empty and returns the
index; `get(index)` returns the preallocated level. Package-private, single-threaded.

### `BitSet3LevelIndexPriceBook`

Three bitmap levels (L0 `long[4096]`, L1 `long[64]`, L2 `long`) per side. Insert sets bits,
remove clears them and prunes empty parent bits. Best price = highest set bit (bids) or lowest
set bit (asks) via `numberOfLeadingZeros` / `numberOfTrailingZeros`. Max index `262_144`.
Package-private; exercised directly by `BitSet3LevelIndexPriceBookTest`.

---

## Prices, symbols, sides

- Prices are **fixed-point longs in ticks**: `priceTicks = price × 10_000` (4 dp).
  `OrderBook.ticks(double)` is the only conversion helper — use it, never `double` in logic.
- `symbolId` is an `int`; books are looked up in an `Int2ObjectHashMap`, no strings on the
  hot path.
- `side`: `0 = BUY` (bids), `1 = SELL` (asks).
- Each book stores prices relative to a `minPriceTick` passed to `setUpOrderBook`, so the
  bitset index stays small. Price arithmetic is done in `long` and checked for overflow before
  casting to the int index.

---

## Matching rules (as implemented)

```
OrderEventProcessor.process(book, event):
  NEW    -> OrderMatcher.matchNew
  CANCEL -> OrderCanceller.cancel
  MODIFY -> OrderModifier.modify

OrderMatcher.matchNew:
  validate:
    orderType not LIMIT/MARKET -> RESULT_REJECTED(UNSUPPORTED_ORDER_TYPE)
    quantity <= 0 -> RESULT_REJECTED(INVALID_QUANTITY)
    orderType == LIMIT && !priceRangeCheck -> RESULT_PRICE_REJECTED (failureReason 0)
    findOrder(orderId) != -1 -> RESULT_REJECTED(DUPLICATE_ORDER_ID)
  effectiveLimit:
    LIMIT  -> event.priceTicks()
    MARKET -> BUY ? Long.MAX_VALUE : Long.MIN_VALUE
  walk opposite side while best price crosses effectiveLimit:
    stop before a fill if !event.hasResultCapacity()
    if MARKET && only one slot left && fill would not complete the order -> stop
      (the last slot is reserved for the terminal cancel)
    self-trade -> RESULT_SELF_TRADE_CANCELED, drop aggressor residual
    fill = min(remaining, headQty)
    update head level (absolute qty); full fill removes the order from the index
    emit execution at the RESTING price
    if head empty, reload best level
  residual > 0 and not self-trade-cancelled and has capacity:
    LIMIT: insertNewOrder at aggressor's limit on its own side
      true  -> RESULT_NEW_ORDER
      false -> RESULT_REJECTED(PRICE_LEVEL_FULL)
      throw -> RESULT_REJECTED(BOOK_FULL)
    MARKET: never insert; RESULT_CANCELLED with MARKET_ORDER_UNFILLED and the remaining qty

OrderCanceller.cancel:
  cancelOrder(orderId) true  -> RESULT_CANCELLED
                       false -> RESULT_REJECTED(ORDER_NOT_FOUND)

OrderModifier.modify:
  orderType != LIMIT -> rejected UNSUPPORTED_ORDER_TYPE (no book mutation)
  findOrder < 0 -> rejected ORDER_NOT_FOUND
  quantity <= 0 -> rejected INVALID_QUANTITY
  !priceRangeCheck -> rejected PRICE_OUT_OF_RANGE
  same price/side:
    qty < existing  -> updateOrderQuantity in place -> RESULT_MODIFIED
    qty == existing -> rejected INVALID_QUANTITY
    qty > existing  -> update quantity + moveToTail -> RESULT_CANCELLED + RESULT_NEW_ORDER
  price/side changed:
    cancelOrderAt -> RESULT_CANCELLED, then replacement matching for requested qty
```

Domain invariants that must not regress:

- **Price-time priority**: better price first, then FIFO within a level.
- **Trade price is always the resting order's price.**
- A limit price is a **bound**, not a target: BUY 201.02 can fill at 200.02.
- The matching thread does **no I/O**, no allocation, no locks.
- Book mutations must correspond to a recorded result; if the result cap prevents recording,
  do not mutate the book.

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
| ORDER_MODIFIED | 5 | seq, orderId, price, quantity | 32 |

`MemoryMappedFileJournaler` is single-writer and appends 8-byte-aligned records to a 128 MB
`READ_WRITE` mapping. It is constructed with either a full base path or a log directory plus a
file prefix; the prefix is the exact base filename (`engine-a.bin` → `engine-a.bin`,
`engine-a.bin.1`, ...), and the directory must already exist. The source segment is passed to
`appendMessage`, so the journaler does not own the logger's ring buffer.

Rotation is double-buffered: the appender holds the current file **A** while a rotator thread
keeps **B**, the next generation (`<base>.1`, `.2`, ...), pre-opened and mapped. When the next
record does not fit, `appendMessage` makes B current, resets the offset and hands A to the
rotator; it never forces, unmaps, closes, opens or maps anything itself. The rotator
force-closes the retired A and then prepares the following file as the new B. The two handoff
slots (`next` and `retired`) live in a padded `Handoff` holder, so the appender's per-record
`writeOffset` line and the rotator's slots cannot false-share. `next` is publish-only: the
rotator writes it with `setRelease`, the appender reads it with `getAcquire` and compares it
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
pinned core. `shutDown()` calls `journaler.beginClose()` before stopping the drain agent, so a
spinning appender cannot block shutdown; `close()` joins the rotator without a timeout, then
force-closes anything still mapped (a failed unmap is rethrown after trying all files).
`close()` is idempotent and must not be called while another thread is appending. Each engine
start (every `Main` run, every JMH trial) leaves a new `logs/trading-journal.bin[.N]` by default;
the JMH engine benchmark instead writes `logs/trading-event.bin[.N]`. Old generations accumulate
until you delete them (`.gitignore` covers `trading-journal.bin*`, `trading-journal.csv`, and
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
ORDER_MODIFIED,51,9001,2000200,60,,,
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

- `MatchingEngineTest` — real engine end to end: starts it, publishes orders,
  `Thread.sleep(50)`, inspects collected results/logger calls and `engine.getBook(0)`. Covers
  resting, crossing, partial fills, self-trade, cancel, modify, and the running setup guard.
  Injects `RecordingLogger` so the suite never writes `logs/trading-journal.bin`. Note each
  `ZeroAllocationOrderBook` preallocates roughly 128 MB of heap arrays for pooled
  `PriceLevel`s; avoid creating multiple books unnecessarily in a test.
- `OrderMatcherTest` — direct matching rules against a real book: resting, crossing, partial
  fills, self-trade, price range/wrap rejection, duplicate/level-full/book-full rejection,
  result cap behavior, multi-level walk, FIFO, and market orders (multi-level sweep, terminal
  `MARKET_ORDER_UNFILLED` cancel, no-liquidity cancel, skipped price range, self-trade stop,
  result-slot reservation, unknown-type/non-positive-quantity rejection).
- `OrderEventProcessorTest` — action dispatch NEW/CANCEL/MODIFY and unknown-action no-op.
- `OrderCancellerTest` — cancel head/interior/unknown order and ignore order type.
- `OrderModifierTest` — in-place decrease, higher-quantity move-to-tail, equal/invalid
  quantity, unknown order, out-of-range price, price/side-change rematch, result cap, and
  non-limit order-type rejection.
- `TradeLoggingHandlerTest` — result-slot → `TradeLogger` mapping for every result type,
  including market partial fills followed by a terminal cancel.
- `OrderEventTest` — result writers, remaining quantity, capacity/cap behavior, order-type
  reset defaults, and terminal-cancel writer stale-slot cleanup.
- `PriceLevelStorageTest` — intrusive list add/remove/move/update, free-list reuse, capacity,
  reset, empty peek sentinels.
- `PriceLevelTest` — FIFO, head reads/updates/full fill, wrap-around, capacity rejection,
  reset/reuse.
- `PriceLevelPoolTest` — preallocation, exhaustion, release reset/reuse, interleaving.
- `OrderBooksTest` — registry create/idempotent setup/lookup with a stub book factory.
- `MatchingPipelineTest` — matching-before-handlers routing, result propagation to logger,
  logger lifecycle, optional user handler omission.
- `ZeroAllocationOrderBookTest` — best-level cache/fallback, price-index-0 visibility,
  same-price reuse, index lookups/accessors, cancel by id/location, duplicate/level-full
  rejection, overflow-safe price checks, pool-index leak guard, partial/full fills.
- `BitSet3LevelIndexPriceBookTest` — direct bitmap insert/remove/best-price tests including
  index 0.
- `MatchingOrderFeedTest` — deterministic mixed feed invariants.
- `JournalReplayerTest` — fixtures written through the real journaler; asserts exact CSV for
  each record type, alignment/stride, roll-on-overflow, whole-roll replay, new-file-per-open,
  numeric generation ordering, directory filtering, deleted generations, `IOException` cases,
  rotation double-buffering/handoff/close behavior, naming validation, and end-to-end
  `ZeroAllocationTradeLogger` writer/reader agreement.
- `StacklessExceptionsTest` / `PreallocatedExceptionsTest` — shared stackless exception
  behavior and singleton identity.

When adding matching behaviour (including cancel/modify/rejects), add rule tests in the
collaborator test and an end-to-end test in `MatchingEngineTest`; the book API alone cannot
express them.

---

## Conventions for agents

- Keep the matching path allocation-free and lock-free. Pre-allocated events and pooled
  levels with primitive fields, heap arrays, or off-heap segments — never per-order allocation.
- Never add I/O, logging-to-console, or blocking calls to `OrderEventProcessor`/`OrderMatcher`/
  `OrderCanceller`/`OrderModifier` or the matching handler.
- Never use `double` for prices or `String` for symbols in the hot path.
- Respect the "shared singleton exception with `fillInStackTrace` disabled" pattern for
  expected rejections — use `StacklessExceptions.illegalState` /
  `StacklessExceptions.illegalArgument` to avoid allocating exceptions or stack traces per
  order.
- If you add a book operation, add it to the `OrderBook` interface and its only implementation,
  `ZeroAllocationOrderBook`.
- `insertNewOrder` must return `false` (not silently drop the order) on duplicate `orderId` or
  full level; callers must emit a matching rejected result.
- Every result writer must initialize every field its consumer reads, because result slots are
  reused off-heap; `RESULT_REJECTED` is not journaled but its failure reason is observable on
  the event.
- Do not mutate the book after the 16-result cap would prevent recording the result.
- Run `./gradlew test` after changes; the engine tests depend on the Disruptor pipeline, so
  they need the JVM args already configured in `build.gradle.kts`.
