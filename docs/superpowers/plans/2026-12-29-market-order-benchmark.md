# Market Order Benchmark Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a matcher-level JMH benchmark for market orders covering full sweeps, terminal cancels, the result-cap boundary, and a crossing-limit baseline.

**Architecture:** One new `MarketOrderBenchmark` class in `src/jmh` with per-scenario `@State(Scope.Thread)` harnesses that preload a reused `ZeroAllocationOrderBook` in `@Setup(Level.Invocation)` and run a fixed batch of reused-`OrderEvent` calls to `OrderMatcher.matchNew`. No production code changes.

**Tech Stack:** Java 25, JMH 1.37, Gradle JMH plugin, JUnit/AssertJ existing suite.

**Spec:** `docs/superpowers/specs/2026-12-29-market-order-benchmark-design.md`

## Global Constraints

- Only add `java-low-latency/src/jmh/java/com/vampireteeth/trading/MarketOrderBenchmark.java`; do not modify production or existing benchmark/feed classes.
- Run tests/compile from `java-low-latency/`; run `git add`/`git commit` from the repository root (`java-low-latency-system/`).
- `BATCH_SIZE = 256`, `MIN_PRICE_TICK = OrderBook.ticks(195.00)`, `BASE_PRICE = OrderBook.ticks(200.00)`, `RESTING_CLIENT_ID = 100`, `AGGRESSOR_CLIENT_ID = 200`, `AGGRESSOR_ID_BASE = 1_000_000L`.
- Measured loop performs no allocation and no setup work; preloading and leftover cleanup happen only in `@Setup(Level.Invocation)`.
- Resting orders use client 100 and ids starting at 1; aggressor events use client 200 and ids starting at `AGGRESSOR_ID_BASE`, so there is no self-trade or duplicate-id rejection.
- Every resting price must satisfy the book's `priceRangeCheck` (price index < 262,144).
- Per-side `PriceLevel` capacity (512) and level count (4096) constrain preload distribution.

## Review Focus

- Leftover resting orders after `marketOrderLastSlotTerminalCancel` invocations must be cancelled before the next preload; otherwise the next invocation's `insertNewOrder` returns `false` and the benchmark throws — covered by the state's leftover-cancel loop and preload insert checks.
- Ten-level preload must stay inside the price-index window (`BASE_PRICE` index 50,000 + `2559 * 50 = 127,950` < 262,144) — covered by the scenario price calculation and successful preload/smoke run.
- Cap preload must respect `PriceLevel` capacity (512 orders/level): 4352 orders spread across 9 levels via `BASE_PRICE + (i >>> 9)` — covered by preload insert checks.
- Empty-book state must not preload or retain resting orders, so it measures only the terminal-cancel path — covered by its setup performing no inserts and market orders never resting.
- Aggressor event reset must set every ingress field needed by validation (`orderType`, `side`, `action`, `quantity`, `priceTicks`, `clientId`, `orderId`, `seq`) so repeated calls do not reuse stale state — covered by the shared event-reset helper.

---

### Task 1: Add `MarketOrderBenchmark`

**Files:**
- Create: `java-low-latency/src/jmh/java/com/vampireteeth/trading/MarketOrderBenchmark.java`

**Interfaces:**
- Consumes: `ZeroAllocationOrderBook(long)`, `OrderMatcher.matchNew(OrderBook, OrderEvent)`, `OrderType.MARKET`, `OrderType.LIMIT`, `OrderAction.NEW`, `Side.BUY`, `Side.SELL`.
- Produces:
  - `public class MarketOrderBenchmark`
  - `static final class Harness` holding one `ZeroAllocationOrderBook book`, `OrderMatcher matcher`, and `OrderEvent event`, plus `resetMarketEvent(long orderId, long quantity)` and `resetLimitEvent(long orderId, long priceTicks, long quantity)` helpers.
  - public static `@State(Scope.Thread)` classes: `OneAskState`, `TenLevelsState`, `PartialCancelState`, `EmptyBookState`, `LastSlotCancelState`, `LimitCrossState`, each owning a `Harness` and a public `@Setup(Level.Invocation) void setUp()`.
  - public `@Benchmark @OperationsPerInvocation(BATCH_SIZE)` methods taking their matching state plus `Blackhole`:
    - `marketOrderSweepsOneAsk(OneAskState, Blackhole)`
    - `marketOrderSweepsTenLevels(TenLevelsState, Blackhole)`
    - `marketOrderPartialFillThenTerminalCancel(PartialCancelState, Blackhole)`
    - `marketOrderEmptyBookTerminalCancel(EmptyBookState, Blackhole)`
    - `marketOrderLastSlotTerminalCancel(LastSlotCancelState, Blackhole)`
    - `limitOrderCrossesOneAsk(LimitCrossState, Blackhole)`

- [ ] **Step 1: Create `MarketOrderBenchmark.java`**

Implement the class as follows:

- `Harness` constructs `new ZeroAllocationOrderBook(MIN_PRICE_TICK)`, `new OrderMatcher()`,
  and `new OrderEvent()`. The event-reset helpers call `event.reset()` and then set every ingress
  field (`orderId`, `clientId = AGGRESSOR_CLIENT_ID`, `symbolId = 0`, `priceTicks`, `quantity`,
  `side = Side.BUY`, `action = OrderAction.NEW`, `orderType`, `seq = orderId`); market events
  set `priceTicks = 0` and `orderType = OrderType.MARKET`, limit events use the supplied crossing
  price and `OrderType.LIMIT`.
- A shared preload helper inserts a sell order through `book.insertNewOrder(...)` with
  `RESTING_CLIENT_ID`, the given price and qty, sequence equal to the id, and throws
  `IllegalStateException` if the call returns `false`.
- State `@Setup(Level.Invocation)` preloads:
  - `OneAskState`, `PartialCancelState`, `LimitCrossState`: 256 sells, ids `1..256`, qty `1`,
    price `BASE_PRICE`.
  - `TenLevelsState`: 2560 sells, ids `1..2560`, qty `1`, price
    `BASE_PRICE + (long) index * 50L` for global index `0..2559` (inserted in increasing price
    order so each market order qty 10 crosses the next 10 distinct levels).
  - `EmptyBookState`: no inserts.
  - `LastSlotCancelState`: maintain a `boolean preloaded` flag; when true, cancel ids
    `1..4352` via `book.cancelOrder(id)` to clear leftovers; then insert 4352 sells, ids
    `1..4352`, qty `1`, price `BASE_PRICE + (long) (i >>> 9)` for global index `0..4351`,
    and set `preloaded = true`.
- Each benchmark method loops `i = 0..BATCH_SIZE - 1`:
  - Reset the state harness's event with order id `AGGRESSOR_ID_BASE + i`.
  - Set market quantity per scenario: `1` for one-ask/empty, `10` for ten-levels, `2` for
    partial-cancel, `17` for last-slot-cancel; limit baseline uses quantity `1` and price
    `BASE_PRICE`.
  - Call `state.harness.matcher.matchNew(state.harness.book, state.harness.event)` and
    `bh.consume(state.harness.event.resultCount())`.

- [ ] **Step 2: Compile the JMH source set**

Run from `java-low-latency/`:

```bash
./gradlew compileJmhJava --console=plain
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 3: Smoke-run one market method and the baseline**

Run a reduced JMH selection:

```bash
./gradlew jmh -PjmhInclude='MarketOrderBenchmark.(marketOrderSweepsOneAsk|limitOrderCrossesOneAsk)' --console=plain
```

Expected: both methods complete with `AverageTime`/`SampleTime` results in `ns/op` and no
benchmark exception. (A full `./gradlew jmh` run remains available for the full matrix.)

- [ ] **Step 4: Run the full test suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/jmh/java/com/vampireteeth/trading/MarketOrderBenchmark.java
git commit -m "add market order matcher benchmark"
```
