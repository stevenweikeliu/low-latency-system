# PriceLevelPool Extraction Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Extract the preallocated `PriceLevel` pool and free-index reuse logic from `ZeroAllocationOrderBook` into a focused `PriceLevelPool` class without changing matching behavior or allocations.

**Architecture:** Add a package-private `PriceLevelPool` owning a fixed `PriceLevel[]`, its free-index queue, acquire/release, and indexed access. Replace the book's raw pool array/queue fields and helper methods with the new class while leaving side price maps, level counts, bitset, and best-level caches in `ZeroAllocationOrderBook`.

**Tech Stack:** Java 25, Gradle Kotlin DSL, Agrona 2.6.1, JUnit 5 + AssertJ, JMH.

**Spec:** `docs/superpowers/specs/2026-12-21-price-level-pool-design.md`

## Global Constraints

- Single matching thread; no locking or synchronization in the pool.
- No per-level allocations after construction; `acquire`, `release`, and `get` stay O(1).
- Keep `OrderBook` public APIs, matching rules, result types, logging, journaling, and cancel/modify semantics unchanged.
- Keep packed-location bit widths derived consistently from the pool capacity.
- Preserve stackless rejection behavior for a full pool.

## Review Focus

- A non-positive pool capacity must be rejected at construction rather than allowing an invalid pool.
- Exhausting the pool must return `-1`, preserving the book's `OrderBook.PRICE_LEVEL_POOL_FULL` path.
- Releasing a level must reset both its price and its order list so reused levels cannot leak stale orders.
- Interleaved acquire/release must return every free index exactly once and preserve FIFO reuse order.
- Packed location decode/encode must continue to match the pool index space after extraction.

---

### Task 1: Add `PriceLevelPool`

**Files:**
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/PriceLevelPool.java`
- Test: `java-low-latency/src/test/java/com/vampireteeth/trading/PriceLevelPoolTest.java`

**Interfaces:**
- Consumes: `PriceLevel` (`reset(long)`, `getPriceTicks()`, `isEmpty()`), `StacklessExceptions.illegalArgument(String)`.
- Produces:
  - `final class PriceLevelPool`
  - `PriceLevelPool(int capacity)`
  - `int capacity()`
  - `int acquire()` — returns a free pool index, or `-1` when exhausted
  - `void release(int index)` — resets `PriceLevel` at `index` to price `0` and returns the index to the free queue
  - `PriceLevel get(int index)` — returns the preallocated level instance

- [ ] **Step 1: Write failing `PriceLevelPoolTest` tests**

```java
package com.vampireteeth.trading;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PriceLevelPoolTest {

    @Test
    void preallocatesCapacityLevelsAndReportsExhaustion() {
        var pool = new PriceLevelPool(3);

        assertThat(pool.capacity()).isEqualTo(3);
        assertThat(pool.acquire()).isEqualTo(0);
        assertThat(pool.acquire()).isEqualTo(1);
        assertThat(pool.acquire()).isEqualTo(2);
        assertThat(pool.acquire()).isEqualTo(-1);
        assertThat(pool.get(0)).isSameAs(pool.get(0));
    }

    @Test
    void releaseResetsLevelAndReturnsIndexForReuse() {
        var pool = new PriceLevelPool(2);
        int first = pool.acquire();
        int second = pool.acquire();
        PriceLevel level = pool.get(first);
        level.reset(2_000_000L);
        level.addOrder(1L, 10L, 100L);

        pool.release(first);

        assertThat(level.getPriceTicks()).isZero();
        assertThat(level.isEmpty()).isTrue();
        assertThat(pool.acquire()).isEqualTo(first);
        assertThat(pool.acquire()).isEqualTo(-1);
        assertThat(pool.get(second)).isSameAs(pool.get(second));
    }

    @Test
    void interleavedReleaseReusesEachFreeIndexOnce() {
        var pool = new PriceLevelPool(3);
        int first = pool.acquire();
        int second = pool.acquire();
        int third = pool.acquire();

        pool.release(second);
        pool.release(first);

        assertThat(pool.acquire()).isEqualTo(second);
        assertThat(pool.acquire()).isEqualTo(first);
        assertThat(pool.acquire()).isEqualTo(-1);
        assertThat(pool.get(third)).isNotNull();
    }

    @Test
    void rejectsNonPositiveCapacityWithStacklessException() {
        assertThatThrownBy(() -> new PriceLevelPool(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("PriceLevelPool capacity must be positive")
                .satisfies(e -> assertThat(e.getStackTrace()).isEmpty());
        assertThatThrownBy(() -> new PriceLevelPool(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./java-low-latency/gradlew -p java-low-latency test --tests 'com.vampireteeth.trading.PriceLevelPoolTest' --console=plain`
Expected: compilation fails because `PriceLevelPool` does not exist.

- [ ] **Step 3: Implement `PriceLevelPool` in `PriceLevelPool.java`**

```java
package com.vampireteeth.trading;

import org.agrona.collections.IntArrayQueue;

final class PriceLevelPool {

    private final PriceLevel[] levels;
    private final IntArrayQueue freeIndexes;

    PriceLevelPool(int capacity) {
        if (capacity <= 0) {
            throw StacklessExceptions.illegalArgument("PriceLevelPool capacity must be positive");
        }
        this.levels = new PriceLevel[capacity];
        this.freeIndexes = new IntArrayQueue(capacity, -1);
        for (int i = 0; i < capacity; i++) {
            levels[i] = new PriceLevel();
            freeIndexes.offerInt(i);
        }
    }

    int capacity() {
        return levels.length;
    }

    int acquire() {
        return freeIndexes.pollInt();
    }

    void release(int index) {
        levels[index].reset(0L);
        freeIndexes.offerInt(index);
    }

    PriceLevel get(int index) {
        return levels[index];
    }
}
```

- [ ] **Step 4: Run `PriceLevelPoolTest` and verify it passes**

Run: `./java-low-latency/gradlew -p java-low-latency test --tests 'com.vampireteeth.trading.PriceLevelPoolTest' --console=plain`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit Task 1**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/PriceLevelPool.java java-low-latency/src/test/java/com/vampireteeth/trading/PriceLevelPoolTest.java
git commit -m "extract price level pool"
```

---

### Task 2: Integrate `PriceLevelPool` into `ZeroAllocationOrderBook`

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/ZeroAllocationOrderBook.java`
- Test: existing `ZeroAllocationOrderBookTest`, `OrderMatcherTest`, `MatchingEngineTest`, and full suite.

**Interfaces:**
- Consumes: `PriceLevelPool(int)`, `acquire()`, `release(int)`, `get(int)` from Task 1.
- Produces: no new public API; `ZeroAllocationOrderBook` uses `PriceLevelPool` internally.

- [ ] **Step 1: Replace raw pool storage and helper methods**

In `ZeroAllocationOrderBook`:
- Remove the `org.agrona.collections.IntArrayQueue` import.
- Replace fields
  `private final PriceLevel[] levelPool = new PriceLevel[LEVEL_POOL_CAPACITY];`
  and `private final IntArrayQueue levelIdxQueue = new IntArrayQueue(...);`
  with `private final PriceLevelPool levelPool = new PriceLevelPool(LEVEL_POOL_CAPACITY);`.
- Remove the constructor loop that created `PriceLevel` instances and offered indexes to `levelIdxQueue`.
- Remove `acquirePriceLevelIdx()` and `releasePriceLevelIdx(int)`.
- Replace `acquirePriceLevelIdx()` calls with `levelPool.acquire()`.
- Replace `releasePriceLevelIdx(idx)` calls with `levelPool.release(idx)`.
- Replace every `levelPool[idx]` access with `levelPool.get(idx)` (in `insertBuy`, `insertSell`, `releaseEmptyLevel`, `orderPrice`, `orderQuantity`, `updateOrderQuantity`, `moveOrderToTail`, and `cancelOrder`).
- Leave `LEVEL_POOL_CAPACITY`, derived `LEVEL_BITS`, side price maps, counts, `priceBook`, and best-level caches unchanged.

- [ ] **Step 2: Run the full test suite**

Run: `./java-low-latency/gradlew -p java-low-latency test --console=plain`
Expected: `BUILD SUCCESSFUL` with all existing tests passing, including `ZeroAllocationOrderBookTest`, `OrderMatcherTest`, and `MatchingEngineTest`.

- [ ] **Step 3: Verify JMH compilation**

Run: `./java-low-latency/gradlew -p java-low-latency jmhJar --console=plain`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 4: Run targeted order-book benchmark check**

Run: `./java-low-latency/gradlew -p java-low-latency jmh -PjmhInclude='ZeroAllocationOrderBookBenchmark.fillHeadThenRestResidual'`
Expected: benchmark completes with allocation effectively zero (`gc.alloc.rate.norm` near zero) and no behavioral regression.

- [ ] **Step 5: Commit Task 2**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/ZeroAllocationOrderBook.java
git commit -m "delegate order book level storage to PriceLevelPool"
```
