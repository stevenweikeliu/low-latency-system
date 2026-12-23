# Review Findings — `origin/main..HEAD` (cancel/modify + OrderList + index refactors)

Review date: 2026-12-21. Reviewed read-only; `./gradlew test` passes.

Status legend: `[ ]` open, `[x]` fixed, `[-]` declined / out of scope.

## Strengths

- Clean responsibility split: `OrderEventProcessor` dispatches, `OrderMatcher` matches,
  `OrderCanceller` cancels, `OrderModifier` modifies; each has focused unit tests plus
  end-to-end coverage in `MatchingEngineTest`.
- `OrderList` intrusive doubly-linked slots + free list are O(1) add/remove/move-to-tail,
  O(1) reset; tests cover head/middle/tail removal, FIFO, free-list reuse, capacity.
- Location packing bit widths derive from capacities with static-init validation.
- Journal type 5 wired end-to-end (`MessageLayout` → `ZeroAllocationTradeLogger` →
  `TradeLoggingHandler` → `JournalReplayer`) with replay tests.
- Result-slot overflow guard and multi-fill `remainingQty` fix.

## Issues

### Critical (Must Fix)

- [x] **1. Self-trade rejections journal stale counterparty data** —
      `OrderEvent.java:194`, `OrderMatcher.java:45,85`, `TradeLoggingHandler.java:27-28`.
      `setSelfTradeRejectedResult()` writes only the result type and never
      `OFF_RESTING_ORDER_ID` / `OFF_RESTING_ORDER_CLIENT_ID`; `TradeLoggingHandler` reads
      both, and `OrderEvent.reset()` does not clear the off-heap result segment, so reused
      ring slots journal stale/zero counterparty data. `TradeLoggingHandlerTest:76-84`
      masks this by pre-populating slot 0 with `setExecutionResult` before overwriting the
      type. Fix: pass resting order id/client id into the writer from `OrderMatcher` and
      add a real matcher test asserting both fields.
      **Fixed:** `setSelfTradeRejectedResult(long restingOrderId, long restingClientId)` now
      writes both fields (plus zero failure reason), both matcher sides pass the resting
      order/client ids, and `OrderMatcherTest` asserts them for immediate and partial-fill
      self-trades. `TradeLoggingHandlerTest` now uses the writer directly.

### Important (Should Fix)

- [x] **2. Price-rejected result can journal a stale failure reason** —
      `OrderEvent.java:199-202`, `TradeLoggingHandler.java:30`. `setPriceRejectedResult()`
      does not set `OFF_FAIL_REASON`, yet the handler logs `failureReason(i)` for
      `RESULT_PRICE_REJECTED`. Same stale-slot issue as #1. Pre-existing.
      **Fixed:** `setPriceRejectedResult()` now clears `OFF_FAIL_REASON`; regression test
      reuses a slot with a prior failure reason through `OrderMatcher` and asserts zero.

- [x] **3. Duplicate `orderId` on NEW corrupts the index invariants** —
      `ZeroAllocationOrderBook.java:115-126,253-260,270-277`. Duplicate order is appended
      to its level, but `putIfAbsent` leaves the index pointing at the original. If the
      duplicate fills, `updateBestAsk/Bid` removes the original's index entry. Test
      `ZeroAllocationOrderBookTest:320` only asserts the index was not overwritten.
      Reject duplicate NEWs before inserting into the level.
      **Fixed:** `OrderMatcher.matchNew` rejects duplicate active ids with
      `RESULT_REJECTED(DUPLICATE_ORDER_ID)` before matching; `insertNewOrder` also detects
      the duplicate with `putIfAbsent` and rolls back the tentative level insert.

- [x] **4. `priceRangeCheck` and `priceIndex` cast inconsistently, allowing wrapped
      prices** — `ZeroAllocationOrderBook.java:204-211` vs `312-315`. `priceRangeCheck`
      does `(int) price - minPriceTick`, `priceIndex` does `(int) (price - minPriceTick)`;
      `minPriceTick + 2^32` passes the check and wraps to index 0. Use overflow-safe long
      arithmetic in both.
      **Fixed:** both paths share `inPriceRange(long)` using `price >= minPriceTick` plus a
      non-negative long delta checked against `MAX_PRICE_INDEXES`; wrapped-price tests cover
      `min ± 2^32`.

- [x] **5. Level-full insertion silently drops the order but reports
      `RESULT_NEW_ORDER`** — `ZeroAllocationOrderBook.java:153,181`,
      `OrderMatcher.java:67-76,106-115`. `insertNewOrder` returns void;
      `addOrderSlot == -1` becomes `MISSING_LOCATION` and is swallowed, yet the matcher
      emits `RESULT_NEW_ORDER` and logs `ORDER_NEW`. Surface failure and emit rejected.
      **Fixed:** `OrderBook.insertNewOrder` returns `boolean`; the matcher emits
      `RESULT_REJECTED(PRICE_LEVEL_FULL)` on `false` and `RESULT_REJECTED(BOOK_FULL)` on
      the shared book-full exceptions.

- [x] **6. Pool index leak when a side's max level count is reached** —
      `ZeroAllocationOrderBook.java:135-142,163-170`. `levelPool.acquire()` runs before
      the `askLevelCount/bidLevelCount == MAX_PRICE_LEVELS` check; throwing
      `ASK_PRICE_ARRAY_FULL` / `BID_PRICE_ARRAY_FULL` leaks the acquired index. Pre-existing.
      **Fixed:** per-side limit is checked before `acquire()`; new-level registration also
      happens only after a slot is allocated. Test fills 4096 ask levels, triggers the
      rejected 4097th, then allocates all 4096 bid levels to prove no index leaked.

- [x] **7. Hot-path benchmark regression from index maintenance** —
      `../.superpowers/sdd/2026-12-20-cancel-modify-order/orderbook-benchmark-{baseline,updated}.log`.
      Same reduced JMH config: `fillHeadThenRestResidual` 8.768 ± 2.296 → 19.816 ± 3.326
      ns/op (~2.3×), `updateBestAskFullFill` 16.996 ± 2.698 → 21.462 ± 4.878 ns/op (~1.26×).
      Partial fill flat. Profile `Long2LongHashMap.putIfAbsent/remove` per match.
      **Addressed:** full fills now get the removed order id directly from
      `updateHeadQuantity` instead of peeking the head twice before `orderIndex.remove`.
      Reduced JMH after the change: `fillHeadThenRestResidual 18.545 ± 2.576 ns/op`,
      `updateBestAskFullFill 28.097 ± 4.486 ns/op`, `updateBestAskPartialFill
      13.877 ± 1.850 ns/op`. The remaining cost is the required single-probe
      `Long2LongHashMap` remove/putIfAbsent per fill/rest (the baseline had no order index and
      could not support cancel/modify); shrinking the initial index capacity to 256 made
      `fillHeadThenRestResidual` much worse (53.1 ns/op) and was reverted to 4096.

### Minor (Nice to Have)

- [x] **8. Result cap silently truncates after 16 while the book keeps mutating** —
      `OrderEvent.java:194-260`. Matching continues past the cap with dropped execution
      results and stale `remainingQty`. Test/document or stop matching at the cap.
      **Fixed:** `OrderEvent.hasResultCapacity()` is checked before every fill and before
      resting a residual, so matching stops before any unrecorded book mutation. Tests cover
      the 17th resting order remaining untouched, a fully-filled 16-slot order, a residual
      dropped at the cap, and a modify with a leading cancelled result hitting the cap.

- [x] **9. `OrderList.peekHead*` throws `ArrayIndexOutOfBoundsException` on empty
      lists** — `OrderList.java:195-205`. `slotOffset(-1)` is `-4`. Guard or document.
      **Fixed:** all three head peeks return `-1` when empty; covered by `PriceLevelStorageTest`.

- [x] **10. Residual docs/tracking churn** — `AGENTS.md` is stale (still says
      cancel/modify unimplemented and describes old ring `PriceLevel`);
      `../docs/superpowers/plans/2026-12-20-cancel-modify-order.md` and its spec are
      untracked while the work is committed.
      **Fixed:** plans/specs are tracked, and `AGENTS.md` was rewritten for the current
      processor/matcher/canceller/modifier split, `OrderList`/`PriceLevelPool`, packed order
      locations, cancel/modify behavior, strict result writers, and result-cap semantics.

## Declined to judge

- No client-id ownership check on cancel/modify — explicit spec non-goal.
- Equal-quantity modify rejected as `INVALID_QUANTITY` — specified.
- Unified `MODIFY` action instead of separate replace — chosen in spec.
- Packed locations memory-only / not journaled — intended.
- Journal file rotation behavior — unchanged in this range.
- Benchmark methodology for newly added `OrderListBenchmark` / full
  `ZeroAllocationOrderBookBenchmark` — only low-count baseline comparison logs available.

## Follow-up work log

- **Critical #1 fixed via TDD** (red: `OrderMatcherTest` failed on
  `restingOrderId(0)`/`restingOrderId(1)`; green: full `./gradlew test` passes).
- **`MatchingEngineBenchmark` mixed feed** uses a deterministic seeded feed (`MatchingOrderFeed`,
  seed 42) with roughly 40% NEW, 30% CANCEL, 30% MODIFY events. Cancel/modify target previously
  issued NEW order ids from a recent 64-order window; half of modifies keep the target's
  resting price/side to exercise the in-place/tail branches and half exercise cancel-and-rematch.
  The feed generator is covered by `MatchingOrderFeedTest` (determinism, action mix, target ids).
- **Full JMH run** (`./gradlew jmh -PjmhInclude=MatchingEngineBenchmark`):
  `avgt 216.288 ± 10.874 ns/op`, `sample 220.557 ± 9.086 ns/op`,
  `gc.alloc.rate.norm 0.484 ± 0.708 B/op` (avg), 0 GC counts. Reduced-run journal replay
  confirmed `ORDER_CANCELLED` and `ORDER_MODIFIED` records are produced by the feed.
  Note: the full run produced 31 GB across 243 journal generations (`logs/trading-event.bin*`),
  removed after the run; repeated benchmark runs will fill disk unless journal output is capped.
- **Optimization 1 (TDD) implemented**: single-probe `cancelOrder` via
  `Long2LongHashMap.remove(orderId)`; `cancelOrderAt(orderId, location)` for
  `OrderModifier` price/side changes (conditional `remove(key, value)` guards stale slots);
  `PriceLevel.setPriceTicks` removes the duplicate `OrderList.reset` on level reuse;
  insert paths keep a local `PriceLevel`; `OrderMatcher` hoists the best-level price out of
  the fill loop. New tests: `ZeroAllocationOrderBookTest.cancelOrderAt...` and
  `PriceLevelTest.setPriceTicks...`.
- **Re-run after optimization 1**: `avgt 215.811 ± 12.738 ns/op`, `sample 226.426 ± 10.027 ns/op`,
  `gc.alloc.rate.norm 0.489 B/op`, 0 GC counts. Effectively flat within run-to-run error
  (random each fork produces a slightly different mixed feed). JFR confirms `PriceLevel.reset`
  and `getPriceTicks` dropped out of the matching-thread top 15; hash-map work remains
  ~17% of matching samples. The publish path is not bottlenecked by matching, so improving
  the matching thread does not move the current publish-latency score.
- **Benchmark rework (TDD)**:
  - `MatchingOrderFeed` deterministic 40/30/30 feed shared by benchmarks; invariant tests added.
  - `MatchingPipeline`/`MatchingEngine` now skip the downstream user-handler stage when no
    handler is supplied (saves an idle pinned spinner); covered by `MatchingPipelineTest`.
  - `MatchingEngineBenchmark` now uses the deterministic feed, no-op logger and no user
    handler; no journal files/disk I/O are produced.
  - Added `MatchingEngineEndToEndBenchmark`: small ring for backpressure, waits for every
    event to pass matching + completion handler, no-op logger, fresh engine/books per JMH
    iteration, per-invocation order-id offsets to avoid collisions.
  - Removed the `stack` profiler from the Gradle JMH config (GC + JFR remain).
- **Latest benchmark results**:
  - `MatchingEngineBenchmark.testOrder` (publish path): `avgt 153.256 ± 7.607 ns/op`,
    `sample 152.711 ± 3.138 ns/op`, `gc.alloc.rate.norm 0.069 B/op`, 0 GC counts.
  - `MatchingEngineEndToEndBenchmark.endToEnd`: `avgt 199.032 ± 4.653 ns/op`,
    `sample 199.549 ± 2.766 ns/op`. Its GC metrics include the per-iteration engine/book
    allocation (`26.98 B/op`, 30 GC counts), so they are not steady-state matching
    allocation numbers.

- **Order-id index experiment (TDD, reverted)**: tested replacing Agrona `Long2LongHashMap`
  with a custom `LongLongOrderIndex` — final interleaved `long[]` key/value table, linear
  probing, backward-shift deletion, 0.65 load factor, 1<<12 initial capacity. Tests covered
  put/get/remove/conditional-remove, resizing, wrap-around deletions, and 50k randomized
  operations against a reference map.
  - E2E result: `199.032 ± 4.653 → 188.656 ± 1.300 ns/op` (~5.2% faster),
    sample `199.549 ± 2.766 → 190.128 ± 2.753 ns/op`.
  - Reverted after user cost/benefit review: ~5% gain was not worth a custom ~200-line
    hash table and its correctness/maintenance risk. Baseline remains Agrona's map (~199 ns/op).
  - E2E JFR still shows index operations ~37% of matching samples (`remove` 14.6%,
    `get` 12.3%, `putIfAbsent` 9.4%); level/`OrderList` path is ~35% aggregate.
  - Capacity probe: per-book active orders grow to ~600k over a 10s iteration, landing on a
    1M-capacity map (~0.58 load), so simple Agrona load-factor tuning has little headroom.

- **OrderList/PriceLevel flatten (kept)**: `PriceLevel` now extends `OrderList` and owns
  the intrusive list state directly (removed the `OrderList orders` field and forwarding
  wrappers; hot list methods marked final). E2E result:
  `199.032 ± 4.653 → 193.432 ± 1.779 ns/op` (~2.8% faster), sample
  `199.549 ± 2.766 → 193.015 ± 2.790 ns/op` (~3.3% faster). Complexity is lower than
  before (no custom algorithm), so kept. JFR shows the `PriceLevel.addOrderSlot` wrapper
  samples disappeared; remaining path is `OrderList.add` 14.6%, `OrderList.allocateSlot`
  8.4%, `PriceLevelPool.get` 3.8%, insert paths ~5.1%, `peekHeadClientId` 2.8%.

## Review remediation log (2026-12-23)

- Fixed open issues #2–#9 via TDD: price-rejection slot cleanup, duplicate order-id rejection,
  overflow-safe price range checks, level-full/book-full rejection, pool-index leak guard,
  result-cap mutation stop, empty-list head peek sentinels, and removal of a redundant
  full-fill head read in the indexed update path.
- Added/store-updated regression tests in `OrderMatcherTest`, `OrderModifierTest`,
  `ZeroAllocationOrderBookTest`, `OrderListTest`, `PriceLevelTest`, and `OrderEventTest`.
  Full `./gradlew test` passes.
- Rewrote `AGENTS.md` to match current code; all review items are now resolved.
- Follow-up refactor: merged `OrderList` into `PriceLevel`; `PriceLevel` now owns the intrusive
  list storage and O(1) operations directly, `OrderList.java` was removed, and the storage
  tests/benchmark were renamed `PriceLevelStorageTest`/`PriceLevelStorageBenchmark`.
- Follow-up refactor: moved `OrderMatcher`, `OrderCanceller`, and `OrderModifier` into
  `OrderEventProcessor.java` and deleted their standalone source files.

## JFR analysis — MatchingEngineBenchmark (2026-12-21)

Recordings: `build/reports/jmh/jfr/com.vampireteeth.trading.MatchingEngineBenchmark.testOrder-{AverageTime,SampleTime}/profile.jfr`.

- **Bottleneck is the matching thread** (`disruptor-pipeline`): it never enters
  `BusySpinWaitStrategy`; downstream threads wait (`pipeline-2` 44%, `pipeline-3` 84%) and
  the journal drainer is idle 61%.
- **Order-id index dominates matching samples** (~24%): `Long2LongHashMap.get` 12.9%
  (`cancelOrder` 6.7%, `OrderModifier`/`findOrder` 6.2%), `putIfAbsent` 5.2%, `remove` 4.2%,
  `compactChain` 1.0%, `Hashing.hash` 0.8%. Concrete waste: `cancelOrder` does `get` then
  `remove` (two probes), and `OrderModifier` price/side change does `findOrder` followed by
  `cancelOrder` (three probes total) despite already having the location.
- **Level/slot churn ~30% of matching samples**: `OrderList.add` 10.6%,
  `PriceLevel.addOrderSlot` 7.9%, `PriceLevelPool.get` 6.3%, `PriceLevel.reset` 6.0%,
  `OrderList.peekHeadClientId` 3.6%, `OrderList.allocateSlot` 2.7%,
  `PriceLevel.getPriceTicks` 2.6%. `PriceLevel`/`OrderList` is reset twice per reuse:
  `PriceLevelPool.release` calls `reset(0L)` and `insertBuy/Sell` calls `reset(price)` again;
  insert path also calls `levelPool.get(idx)` twice, and the matching loop reloads
  `getPriceTicks()` every iteration.
- **Logging thread result reads are FFM-bound**: `Unsafe.getIntUnaligned` 27.4% of
  logging-thread samples + bounds/session/alignment checks (~7%) from
  `OrderEvent.getInt`/`MemorySegment.get` while iterating result slots. Heap primitive
  result storage or at least a heap `resultType` cache would remove this check overhead.
- **Busy-spin cost / no-op stage**: four pinned engine threads use ~3.5 cores total; the
  no-op user handler stage spins 84% of the time (`pipeline-3`). Skipping/omitting a no-op
  handler and/or making non-matching wait strategies configurable would free a core.
- **Benchmark noise**: building with `stack` profiler causes ~4.3k `ThreadDump` VM
  operations (~435ms) and >91% of sampled allocations (`ArrayList$Itr`); `jdk.ThreadSleep`
  ~4.3k. Use JFR/GC profilers separately for clean numbers. Full run wrote 31 GB / 243
  journal generations through the real journaler; a no-op/in-memory logger option would
  avoid disk/system noise when benchmarking the matching path.
- **Not an allocation problem**: 0 GC counts, 0.484 B/op normalised allocation; allocation
  samples are dominated by the JMH stack profiler itself.

### New benchmark JFR analysis (40/30/30 deterministic feed)

Recordings: `MatchingEngineEndToEndBenchmark.endToEnd-{AverageTime,SampleTime}` and
`MatchingEngineBenchmark.testOrder-{AverageTime,SampleTime}`.

- **End-to-end benchmark now exposes matching as the bottleneck**: publish-only is
  ~153 ns/op, end-to-end ~199 ns/op; matching thread has no wait samples, while trade logging
  and completion handler wait 78% / 89% of their samples respectively.
- **Order-id index is now the clear top target** (~37% of matching-thread samples in E2E):
  `Long2LongHashMap.remove` 16.2%, `get` 12.6%, `putIfAbsent` 8.4% (30% cancel + 30% modify
  means more lookups/removals per new order than the old feed). Next experiments: tune
  Agrona map initial capacity/load factor, then benchmark a custom primitive table
  (bucket-chain or tombstone open addressing) that avoids `compactChain` on removal.
- **Level/order-list path ~35-40% aggregate**: `OrderList.add` 12.9%,
  `PriceLevel.addOrderSlot` 7.6%, `PriceLevelPool.get` 4.5%, insert paths 4.7%,
  `peekHeadClientId` 2.9%, `releaseEmptyLevel` 1.8%, `allocateSlot` 1.7%,
  `getPriceTicks` 1.6%. Remaining work here is cache/layout locality and indirection
  (`PriceLevel -> OrderList -> long[]`), not redundant resets (already removed).
- **Logging/FFM is not the E2E bottleneck**: logging thread still spends ~7% of its samples
  in `Unsafe.getIntUnaligned` result reads, but waits 78% of the time; defer heap result
  storage until logging or real-journal throughput becomes limiting.
- **Spinning threads still burn cores**: no-op logging and completion handler stages each
  spin ~12.5% of machine CPU (one core each) despite waiting most of the time. Configurable
  non-matching wait strategies or skipping the no-op logging stage can free those cores.
- **Benchmark noise improved**: VM operations dropped from ~4.3k to ~103 and allocation
  samples are now setup-related (`Cleaner.register` 58%, `MemorySegment` arena 16%,
  `OrderList` 13%, `Long2LongHashMap` 12%) rather than stack-profiler thread dumps.
  E2E GC metrics still include per-JMh-iteration engine/book allocation; ignore
  `gc.alloc.rate.norm` / GC counts for E2E and use the publish benchmark for steady-state
  allocation (0.069 B/op, 0 GC).

### Suggested order

1. Single-probe `cancelOrder` + cancel-by-location from `OrderModifier`; remove redundant
   `PriceLevel` reset and repeated `levelPool.get`; hoist best-level price read.
2. Optimize `OrderEvent` result reads/writes (heap primitive storage or heap result-type
   cache) and re-profile the logging thread.
3. Allow skipping a no-op user handler and make wait/idle strategies configurable for
   non-hot stages; pin/isolate benchmark workers if using affinity.
4. Clean benchmark profiler/journal setup, then re-run the mixed-feed benchmark after each
   change.
5. Use `MatchingEngineEndToEndBenchmark` (matching-bound) for matching-path optimizations and
   `MatchingEngineBenchmark` (publish-bound) for producer-path changes.

## Recommendations

- Make every result writer fully initialize fields its consumers read, or zero slots;
  test through `OrderMatcher`, not by pre-populating event slots.
- Add an `OrderBook.insertNewOrder` result so matcher can reject duplicate IDs and
  level-full cleanly.
- Re-run reduced benchmarks after fixes and refresh `AGENTS.md`.
