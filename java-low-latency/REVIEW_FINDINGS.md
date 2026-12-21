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

- [ ] **2. Price-rejected result can journal a stale failure reason** —
      `OrderEvent.java:199-202`, `TradeLoggingHandler.java:30`. `setPriceRejectedResult()`
      does not set `OFF_FAIL_REASON`, yet the handler logs `failureReason(i)` for
      `RESULT_PRICE_REJECTED`. Same stale-slot issue as #1. Pre-existing.

- [ ] **3. Duplicate `orderId` on NEW corrupts the index invariants** —
      `ZeroAllocationOrderBook.java:115-126,253-260,270-277`. Duplicate order is appended
      to its level, but `putIfAbsent` leaves the index pointing at the original. If the
      duplicate fills, `updateBestAsk/Bid` removes the original's index entry. Test
      `ZeroAllocationOrderBookTest:320` only asserts the index was not overwritten.
      Reject duplicate NEWs before inserting into the level.

- [ ] **4. `priceRangeCheck` and `priceIndex` cast inconsistently, allowing wrapped
      prices** — `ZeroAllocationOrderBook.java:204-211` vs `312-315`. `priceRangeCheck`
      does `(int) price - minPriceTick`, `priceIndex` does `(int) (price - minPriceTick)`;
      `minPriceTick + 2^32` passes the check and wraps to index 0. Use overflow-safe long
      arithmetic in both.

- [ ] **5. Level-full insertion silently drops the order but reports
      `RESULT_NEW_ORDER`** — `ZeroAllocationOrderBook.java:153,181`,
      `OrderMatcher.java:67-76,106-115`. `insertNewOrder` returns void;
      `addOrderSlot == -1` becomes `MISSING_LOCATION` and is swallowed, yet the matcher
      emits `RESULT_NEW_ORDER` and logs `ORDER_NEW`. Surface failure and emit rejected.

- [ ] **6. Pool index leak when a side's max level count is reached** —
      `ZeroAllocationOrderBook.java:135-142,163-170`. `levelPool.acquire()` runs before
      the `askLevelCount/bidLevelCount == MAX_PRICE_LEVELS` check; throwing
      `ASK_PRICE_ARRAY_FULL` / `BID_PRICE_ARRAY_FULL` leaks the acquired index. Pre-existing.

- [ ] **7. Hot-path benchmark regression from index maintenance** —
      `../.superpowers/sdd/2026-12-20-cancel-modify-order/orderbook-benchmark-{baseline,updated}.log`.
      Same reduced JMH config: `fillHeadThenRestResidual` 8.768 ± 2.296 → 19.816 ± 3.326
      ns/op (~2.3×), `updateBestAskFullFill` 16.996 ± 2.698 → 21.462 ± 4.878 ns/op (~1.26×).
      Partial fill flat. Profile `Long2LongHashMap.putIfAbsent/remove` per match.

### Minor (Nice to Have)

- [ ] **8. Result cap silently truncates after 16 while the book keeps mutating** —
      `OrderEvent.java:194-260`. Matching continues past the cap with dropped execution
      results and stale `remainingQty`. Test/document or stop matching at the cap.

- [ ] **9. `OrderList.peekHead*` throws `ArrayIndexOutOfBoundsException` on empty
      lists** — `OrderList.java:195-205`. `slotOffset(-1)` is `-4`. Guard or document.

- [ ] **10. Residual docs/tracking churn** — `AGENTS.md` is stale (still says
      cancel/modify unimplemented and describes old ring `PriceLevel`);
      `../docs/superpowers/plans/2026-12-20-cancel-modify-order.md` and its spec are
      untracked while the work is committed.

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
- **`MatchingEngineBenchmark` mixed feed** now generates roughly 70% NEW, 15% CANCEL,
  15% MODIFY events. Cancel/modify target previously issued NEW order ids from a recent
  64-order window; half of modifies keep the target's resting price/side to exercise the
  in-place/tail branches and half exercise cancel-and-rematch.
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

### Suggested order

1. Single-probe `cancelOrder` + cancel-by-location from `OrderModifier`; remove redundant
   `PriceLevel` reset and repeated `levelPool.get`; hoist best-level price read.
2. Optimize `OrderEvent` result reads/writes (heap primitive storage or heap result-type
   cache) and re-profile the logging thread.
3. Allow skipping a no-op user handler and make wait/idle strategies configurable for
   non-hot stages; pin/isolate benchmark workers if using affinity.
4. Clean benchmark profiler/journal setup, then re-run the mixed-feed benchmark after each
   change.

## Recommendations

- Make every result writer fully initialize fields its consumers read, or zero slots;
  test through `OrderMatcher`, not by pre-populating event slots.
- Add an `OrderBook.insertNewOrder` result so matcher can reject duplicate IDs and
  level-full cleanly.
- Re-run reduced benchmarks after fixes and refresh `AGENTS.md`.
