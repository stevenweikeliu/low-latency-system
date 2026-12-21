# Cancel and Modify Orders Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add O(1) cancel and unified modify support for resting orders, with explicit result/log types, named side/action constants, and a dedicated `OrderList` benchmark.

**Architecture:** Extract per-price order storage into an intrusive doubly linked `OrderList` over a fixed 512-slot pool with an intrusive free list. `PriceLevel` delegates to it; `ZeroAllocationOrderBook` adds a per-book `orderId -> location` index; `OrderMatcher` implements cancel/modify semantics; new result and journal message types record modification.

**Tech Stack:** Java 25, Gradle Kotlin DSL, Agrona 2.6.1, Disruptor 4.0.0, JUnit 5 + AssertJ, JMH.

**Spec:** `docs/superpowers/specs/2026-12-20-cancel-modify-order-design.md`

## Global Constraints

- Keep the matching path allocation-free and lock-free; no per-order objects.
- Single matching thread; no synchronization inside `OrderList` or `PriceLevel`.
- Prices are fixed-point ticks; do not use `double` in matching logic.
- Active `orderId`s are unique per symbol book; duplicate `NEW` must not overwrite an active index entry.
- Implement increments in order; run `./gradlew test` after each increment and stop for review between increments.

## Review Focus

- Removing a non-head slot must preserve FIFO order and total volume of all remaining orders.
- Moving a slot to the tail must not double-count it or corrupt head/tail when it is the only order or already the tail.
- `reset()` on a non-empty `OrderList` must make all 512 slots reusable again despite stale links.
- Free-list reuse after interleaved add/remove must never hand out an active slot or lose capacity.
- Cancelling/modifying an unknown `orderId` must not mutate the book, and a modify with an invalid price must leave the old order intact.

---

### Task 1: `OrderList` storage + tests + benchmark

**Files:**
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderList.java`
- Create: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderListTest.java`
- Create: `java-low-latency/src/jmh/java/com/vampireteeth/trading/OrderListBenchmark.java`

**Interfaces:**
- Produces package-private `final class OrderList`:
  - `int add(long orderId, long quantity, long clientId)` (slot or `-1`)
  - `long remove(int slot)` (removed orderId)
  - `void updateQuantity(int slot, long newQuantity)`
  - `void moveToTail(int slot)`
  - `int head()`, `int tail()`, `int size()`, `boolean isEmpty()`, `long totalVolume()`
  - `long orderId(int slot)`, `long quantity(int slot)`, `long clientId(int slot)`
  - `long peekHeadOrderId()`, `long peekHeadQuantity()`, `long peekHeadClientId()`
  - `void reset()`

- [ ] **Step 1: Write failing `OrderListTest` cases**

Cover add/head peeks, FIFO insertion, arbitrary remove (head/middle/tail) preserving order and volume, returned orderId, free-list reuse, capacity `-1`, update quantity, move-to-tail from head/middle/already-tail, reset non-empty, and churn past capacity after reset. Assertions use exact orderIds/quantities/totalVolume and `isEmpty()`, `size()`.

- [ ] **Step 2: Run tests to verify failure**

Run: `./gradlew test --tests com.vampireteeth.trading.OrderListTest --console=plain`
Expected: compilation failure / tests fail because `OrderList` does not exist.

- [ ] **Step 3: Implement `OrderList`**

Use `long[512 * 4]` slots (`orderId`, `quantity`, `clientId`, packed `prev`/`next`), `slotOffset(slot) = slot << 2`, `NIL = -1`, doubly linked active list, singly linked `freeHead`, `nextUnused`, `count`, `totalVolume`. Implement O(1) add/remove/update/move/reset as specified.

- [ ] **Step 4: Run `OrderListTest` and full tests**

Run: `./gradlew test --console=plain`
Expected: all tests pass.

- [ ] **Step 5: Add `OrderListBenchmark`**

Add JMH benchmarks for append tail, remove head, remove middle, move-to-tail, update quantity, reset, and steady-state remove+append/free-list churn. Verify compile with `./gradlew jmhJar --console=plain` and run targeted benchmark with existing JMH setup/direct classpath.

- [ ] **Step 6: Commit Task 1**

Commit only `OrderList`, `OrderListTest`, and `OrderListBenchmark`.

---

### Task 2: Side and action constants

**Files:**
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/Side.java`
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderAction.java`
- Modify: main/jmh/test files using magic `0/1` side or `0/1/2` action values.

**Interfaces:**
- `public final class Side` with `public static final int BUY = 0; SELL = 1;`
- `public final class OrderAction` with `public static final int NEW = 0; CANCEL = 1; MODIFY = 2;`

- [ ] **Step 1:** Add constant classes and replace magic side/action literals in production code, benchmark code, and tests where they represent side/action semantics.
- [ ] **Step 2:** Run `./gradlew test --console=plain`; expected all pass.
- [ ] **Step 3:** Commit constants refactor.

---

### Task 3: `PriceLevel` delegates to `OrderList`

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/PriceLevel.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/PriceLevelTest.java`

**Interfaces:**
- `PriceLevel` keeps existing public API and adds package-private slot operations:
  - `int addOrderSlot(long orderId, long quantity, long clientId)`
  - `long removeSlot(int slot)`, `void updateQuantity(int slot, long newQuantity)`, `void moveToTail(int slot)`
  - `long orderIdAt(int slot)`, `long quantityAt(int slot)`, `long clientIdAt(int slot)`

- [ ] **Step 1:** Add/extend `PriceLevelTest` for delegation equivalence (head peeks, partial/full fill, removeHead, reset, totalVolume, slot methods).
- [ ] **Step 2:** Run failing test.
- [ ] **Step 3:** Replace `PriceLevel` ring storage with `OrderList` delegation; preserve `updateHeadQuantity(0)` removing head.
- [ ] **Step 4:** Run `./gradlew test --console=plain`; expected pass including `PriceLevelBenchmark` compile via `./gradlew jmhJar --console=plain`.
- [ ] **Step 5:** Commit Task 3.

---

### Task 4: Order index and book storage operations

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderBook.java`
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/ZeroAllocationOrderBook.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/ZeroAllocationOrderBookTest.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderBooksTest.java`

**Interfaces:**
- `OrderBook` adds:
  - `long findOrder(long orderId)` (packed location or `-1`)
  - `long orderPrice(long location)`, `int orderSide(long location)`, `long orderQuantity(long location)`
  - `void updateOrderQuantity(long location, long newQuantity)`
  - `void moveOrderToTail(long location)`
  - `boolean cancelOrder(long orderId)`
- Location packing: `(side << SIDE_SHIFT) | (levelPoolIdx << SLOT_BITS) | slot`, with
  `SLOT_BITS`/`LEVEL_BITS` derived from `OrderList.CAPACITY` and `LEVEL_POOL_CAPACITY`
  (currently 9 + 13 bits, side at bit 22) and `-1` reserved as the missing sentinel.

- [ ] **Step 1:** Add `ZeroAllocationOrderBookTest` cases for find missing/found, cancel head/middle/tail, level cleanup on last order, index cleanup on full fill through `updateBestBid/Ask`, update quantity, move-to-tail.
- [ ] **Step 2:** Implement `Long2LongHashMap` index and slot delegation in `ZeroAllocationOrderBook`; update stub in `OrderBooksTest`.
- [ ] **Step 3:** Run `./gradlew test --console=plain`; expected pass.
- [ ] **Step 4:** Commit Task 4.

---

### Task 5: New modify result/log message and result fixes

**Files:**
- Modify: `OrderEvent.java`, `MessageLayout.java`, `TradeLogger.java`, `ZeroAllocationTradeLogger.java`, `TradeLoggingHandler.java`, `JournalReplayer.java`
- Modify tests: `TradeLoggingHandlerTest.java`, `JournalReplayerTest.java`, logger stubs in `MatchingEngineTest`, `MatchingPipelineTest`.

**Interfaces:**
- `RESULT_MODIFIED = 5`, `RESULT_REJECTED = 6`
- Rejection reasons: `ORDER_NOT_FOUND = 1`, `INVALID_QUANTITY = 2`, `PRICE_OUT_OF_RANGE = 3`
- `setModifiedResult(long remainingQuantity)`, `setRejectedResult(byte reason)`
- `MSG_TYPE_ORDER_MODIFIED = 5`, 32-byte payload, `ORDER_MODIFIED` CSV row.
- `TradeLogger.logOrderModified(long seq, long orderId, long price, long quantity)`.

- [ ] **Step 1:** Add failing tests for `RESULT_MODIFIED` -> `ORDER_MODIFIED`, rejected no-log, result-slot overflow guard, and journal encode/replay row.
- [ ] **Step 2:** Implement result/message/logger/replayer changes and fix result-slot guard/remaining-quantity semantics.
- [ ] **Step 3:** Run `./gradlew test --console=plain`; expected pass.
- [ ] **Step 4:** Commit Task 5.

---

### Task 6: `OrderMatcher` cancel/modify behavior

**Files:**
- Modify: `OrderMatcher.java`, `OrderEvent.java`, `OrderMatcherTest.java`, `MatchingEngineTest.java`.

**Interfaces:**
- Consumes book location methods from Task 4 and result types from Task 5.

- [ ] **Step 1:** Add failing rule tests for cancel found/missing, modify lower/increase/equal, missing, zero/negative qty, price/side change matching and residual, out-of-range price, self-trade interaction, FIFO/priority outcomes.
- [ ] **Step 2:** Implement `CANCEL` and unified `MODIFY` in `OrderMatcher`; track self-trade locally so old cancel result does not suppress residual resting.
- [ ] **Step 3:** Add end-to-end `MatchingEngineTest` cases for cancel and modify paths.
- [ ] **Step 4:** Run `./gradlew test --console=plain`; expected pass.
- [ ] **Step 5:** Commit Task 6.

---

### Task 7: Docs and final verification

**Files:**
- Modify: `java-low-latency/AGENTS.md`

- [ ] **Step 1:** Document `OrderList`, order index, cancel/modify semantics, new result/log types, constants, tests, and benchmarks.
- [ ] **Step 2:** Run `./gradlew test --console=plain`; expected all pass.
- [ ] **Step 3:** Run targeted `OrderListBenchmark` and `MatchingEngineBenchmark` after removing `logs/`; remove generated `logs/` afterward.
- [ ] **Step 4:** Commit Task 7 and report results.
