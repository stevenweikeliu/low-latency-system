# Market Orders Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add market orders (`OrderType.MARKET`) that sweep the opposite book without a limit price and never rest, reporting any unfilled remainder as one terminal `RESULT_CANCELLED` with reason `MARKET_ORDER_UNFILLED`.

**Architecture:** Carry an explicit `orderType` on `OrderEvent` (default `LIMIT`). Split `OrderMatcher` into validation, a shared sweep parameterized by an effective limit price, and a remainder stage that either rests (`LIMIT`) or cancels (`MARKET`). `MatchingEngine` gets a generalized `publishOrder(..., orderType)` overload plus a `publishMarketOrder(...)` convenience method.

**Tech Stack:** Java 25, Gradle Kotlin DSL, JUnit 5 + AssertJ, Disruptor/Agrona.

**Spec:** `docs/superpowers/specs/2026-12-29-market-orders-design.md`

## Global Constraints

- Matching path is single-threaded, allocation-free, lock-free, and does no I/O.
- No `double` prices or `String` symbols in the hot path; prices stay fixed-point ticks.
- Book mutations must correspond to a recorded result; stop before mutating when the result cap prevents recording.
- Every result writer initializes every field its consumers read (off-heap result slots are reused).
- Trade price is always the resting order's price.
- Self-trade prevention keeps existing behavior: stop the sweep, emit `RESULT_SELF_TRADE_CANCELED`, drop the residual, no extra cancel.
- Unknown order types are rejected (`UNSUPPORTED_ORDER_TYPE`), never silently treated as `LIMIT`.
- Result slot layout, 16-slot cap, journal message types, and message payload layouts do not change.
- Existing limit-order behavior, result ordering, and journal logging remain unchanged.
- Run tests from `java-low-latency/` with `./gradlew test --console=plain`.
- Run `git add`/`git commit` commands from the repository root (`java-low-latency-system/`).

## Review Focus

- A market order with `priceTicks` zero or out of range must not be price-rejected and must not use that price for any book mutation — covered by `OrderMatcherTest.marketOrderSkipsPriceRangeCheckAndDoesNotRest`.
- The 16th result slot boundary must report either executions plus terminal cancel, a final full fill without cancel, or a self-trade result without a second cancel — covered by `marketOrderReservesLastResultSlotForTerminalCancel`, `marketOrderUsesLastResultSlotForAFinalFullFill`, and `marketSelfTradeInLastResultSlotDoesNotAppendCancel`.
- A reused `OrderEvent` slot must default to `LIMIT`, and the terminal-cancel writer must overwrite a stale failure reason while initializing `remainingQty` — covered by `OrderEventTest.resetDefaultsOrderTypeToLimit` and `OrderEventTest.cancelledResultWriterOverwritesStaleFailureReasonAndInitializesRemaining`.
- A zero-liquidity market order must emit exactly one terminal cancel carrying the full remaining quantity, never zero results — covered by `OrderMatcherTest.marketOrderWithNoLiquidityCancelsWithFullRemainingQuantity`.
- `CANCEL` with a non-limit order type must still cancel by id, while `MODIFY` with a non-limit order type must reject before removing the resting order — covered by `OrderCancellerTest.cancelIgnoresOrderTypeAndCancelsByOrderId` and `OrderModifierTest.modifyWithMarketOrderTypeRejectsWithoutCancellingTheRestingOrder`.
- New-order validation (unknown type, non-positive quantity, duplicate active id) must reject before any book mutation — covered by `OrderMatcherTest` rejection tests.

---

### Task 1: Order type, reasons, and event writers

**Files:**
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderType.java`
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderEvent.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderEventTest.java`

**Interfaces:**
- Produces:
  - `public final class OrderType { public static final int LIMIT = 0; public static final int MARKET = 1; }`
  - `OrderEvent.orderType` package-private `int` field; `public int OrderEvent.orderType()`
  - `OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE = 7`
  - `OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED = 8`
  - `public boolean OrderEvent.hasResultCapacity()` and `public boolean OrderEvent.hasResultCapacity(int reservedSlots)`
  - `public void OrderEvent.setCancelledResult(byte reason, long remainingQuantity)`

- [ ] **Step 1: Write the failing `OrderEventTest` cases**

Add these tests to `OrderEventTest`:

```java
@Test
void resetDefaultsOrderTypeToLimit() {
    OrderEvent event = event(100L);
    event.orderType = OrderType.MARKET;

    event.reset();

    assertThat(event.orderType()).isEqualTo(OrderType.LIMIT);
}

@Test
void cancelledResultWriterOverwritesStaleFailureReasonAndInitializesRemaining() {
    OrderEvent event = event(250L);
    event.setRejectedResult(OrderEvent.RejectionReason.INVALID_QUANTITY);
    event.incResultCount();

    event.reset();
    event.quantity = 250L;
    event.setCancelledResult(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED, 190L);
    event.incResultCount();

    assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(event.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(event.remainingQty()).isEqualTo(190L);
    assertThat(event.isCancelled()).isTrue();
}

@Test
void reservedResultCapacityAccountsForTheReservedSlot() {
    OrderEvent event = event(1_000L);
    for (int i = 0; i < 14; i++) {
        event.setExecutionResult(2_000_000L + i, 1L, i, 100L);
        event.incResultCount();
    }
    assertThat(event.hasResultCapacity(1)).isTrue();

    event.setExecutionResult(2_000_014L, 1L, 14, 100L);
    event.incResultCount();

    assertThat(event.resultCount()).isEqualTo(15);
    assertThat(event.hasResultCapacity()).isTrue();
    assertThat(event.hasResultCapacity(1)).isFalse();

    event.setCancelledResult(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED, 1L);
    event.incResultCount();
    assertThat(event.hasResultCapacity()).isFalse();
}
```

- [ ] **Step 2: Run `OrderEventTest` to verify failure**

Run:

```bash
./gradlew test --tests 'com.vampireteeth.trading.OrderEventTest' --console=plain
```

Expected: compilation failure because `OrderType`, `orderType()`, the new rejection reasons, `hasResultCapacity(int)`, and `setCancelledResult(byte, long)` do not exist.

- [ ] **Step 3: Implement `OrderType` and `OrderEvent` additions**

Create `OrderType.java`:

```java
package com.vampireteeth.trading;

/**
 * Named order type values used by ingress events and the matcher.
 */
public final class OrderType {

    public static final int LIMIT = 0;
    public static final int MARKET = 1;

    private OrderType() {
    }
}
```

In `OrderEvent`:

- Add package-private `int orderType;` beside `action`.
- In `reset()`: set `orderType = OrderType.LIMIT;`.
- Add `public int orderType() { return orderType; }`.
- In `RejectionReason`: add `UNSUPPORTED_ORDER_TYPE = 7` and `MARKET_ORDER_UNFILLED = 8`.
- Replace `hasResultCapacity()` with:

```java
public boolean hasResultCapacity() {
    return hasResultCapacity(0);
}

public boolean hasResultCapacity(int reservedSlots) {
    return resultCount < MAX_RESULT_COUNT - reservedSlots;
}
```

- Add the terminal cancel writer:

```java
public void setCancelledResult(byte reason, long remainingQuantity) {
    if (resultCount >= MAX_RESULT_COUNT) return;
    remainingQty = remainingQuantity;
    remainingInitialized = true;
    putByte(resultCount, OFF_FAIL_REASON, reason);
    putInt(resultCount, OFF_RES_TYPE, ResultType.RESULT_CANCELLED);
}
```

- [ ] **Step 4: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL` with all existing tests passing.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/OrderType.java \
        java-low-latency/src/main/java/com/vampireteeth/trading/OrderEvent.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderEventTest.java
git commit -m "add order type and market cancellation result state"
```

---

### Task 2: Staged matcher with market order support

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderEventProcessor.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderMatcherTest.java`

**Interfaces:**
- Consumes: `OrderType.LIMIT`, `OrderType.MARKET`, `OrderEvent.orderType()`, `OrderEvent.hasResultCapacity(int)`, `OrderEvent.setCancelledResult(byte, long)`, `OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE`, `OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED` from Task 1.
- Produces: unchanged `void OrderMatcher.matchNew(OrderBook book, OrderEvent event)` and `void OrderMatcher.matchReplacement(OrderBook book, OrderEvent event, long remaining)`; internal stages `validateNew`, `effectiveLimit`, `finishRemainder`.

- [ ] **Step 1: Write the failing `OrderMatcherTest` cases**

Add a helper to `OrderMatcherTest`:

```java
private static OrderEvent marketOrder(long orderId, long clientId, int side, long quantity) {
    OrderEvent event = newOrder(orderId, clientId, side, 0L, quantity);
    event.orderType = OrderType.MARKET;
    return event;
}
```

Add these tests:

```java
@Test
void marketBuySweepsMultipleAsksAndFullyFills() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 60));
    matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 40));
    OrderEvent buy = marketOrder(3, 300, Side.BUY, 100);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(2);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_000);
    assertThat(buy.filledQty(0)).isEqualTo(60);
    assertThat(buy.restingOrderId(0)).isEqualTo(1);
    assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(buy.executedPriceTicks(1)).isEqualTo(2_000_200);
    assertThat(buy.filledQty(1)).isEqualTo(40);
    assertThat(buy.restingOrderId(1)).isEqualTo(2);
    assertThat(buy.remainingQty()).isZero();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void marketSellSweepsMultipleBidsAndFullyFills() {
    matcher.matchNew(book, newOrder(1, 100, Side.BUY, 2_000_200, 50));
    matcher.matchNew(book, newOrder(2, 200, Side.BUY, 2_000_000, 50));
    OrderEvent sell = marketOrder(3, 300, Side.SELL, 100);

    matcher.matchNew(book, sell);

    assertThat(sell.resultCount()).isEqualTo(2);
    assertThat(sell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(sell.executedPriceTicks(0)).isEqualTo(2_000_200);
    assertThat(sell.filledQty(0)).isEqualTo(50);
    assertThat(sell.restingOrderId(0)).isEqualTo(1);
    assertThat(sell.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(sell.executedPriceTicks(1)).isEqualTo(2_000_000);
    assertThat(sell.filledQty(1)).isEqualTo(50);
    assertThat(sell.restingOrderId(1)).isEqualTo(2);
    assertThat(sell.remainingQty()).isZero();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void partialMarketBuyEmitsExecutionsThenTerminalCancel() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 60));
    matcher.matchNew(book, newOrder(2, 200, Side.SELL, 2_000_200, 40));
    OrderEvent buy = marketOrder(3, 300, Side.BUY, 250);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(3);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(2)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(buy.failureReason(2))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(buy.remainingQty()).isEqualTo(150L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void marketOrderWithNoLiquidityCancelsWithFullRemainingQuantity() {
    OrderEvent buy = marketOrder(3, 300, Side.BUY, 120);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(buy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(buy.remainingQty()).isEqualTo(120L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);
}

@Test
void marketOrderSkipsPriceRangeCheckAndDoesNotRest() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
    OrderEvent buy = marketOrder(2, 200, Side.BUY, 100);
    buy.priceTicks = 1_900_000; // outside the configured price range

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(buy.executedPriceTicks(0)).isEqualTo(2_000_200);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void marketOrderRejectsDuplicateActiveId() {
    matcher.matchNew(book, newOrder(5, 100, Side.SELL, 2_000_000, 10));
    OrderEvent buy = marketOrder(5, 200, Side.BUY, 10);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(buy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.DUPLICATE_ORDER_ID);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(5);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void newOrderRejectsUnsupportedOrderTypeWithoutMutatingTheBook() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 10));
    OrderEvent buy = newOrder(2, 200, Side.BUY, 2_000_200, 10);
    buy.orderType = 99;

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(1);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(buy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void newOrderRejectsNonPositiveQuantityWithoutMutatingTheBook() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_000, 10));
    OrderEvent limitBuy = newOrder(2, 200, Side.BUY, 2_000_200, 0);
    OrderEvent marketSell = marketOrder(3, 300, Side.SELL, -1);

    matcher.matchNew(book, limitBuy);
    matcher.matchNew(book, marketSell);

    assertThat(limitBuy.resultCount()).isEqualTo(1);
    assertThat(limitBuy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(limitBuy.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
    assertThat(marketSell.resultCount()).isEqualTo(1);
    assertThat(marketSell.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(marketSell.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.INVALID_QUANTITY);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(1);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(10);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void marketOrderStopsOnSelfTradeWithoutExtraCancel() {
    matcher.matchNew(book, newOrder(1, 101, Side.SELL, 1_999_200, 100));
    matcher.matchNew(book, newOrder(2, 100, Side.SELL, 1_999_800, 100));
    OrderEvent buy = marketOrder(3, 100, Side.BUY, 200);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(2);
    assertThat(buy.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.executedPriceTicks(0)).isEqualTo(1_999_200);
    assertThat(buy.filledQty(0)).isEqualTo(100);
    assertThat(buy.restingOrderId(0)).isEqualTo(1);
    assertThat(buy.resultType(1)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
    assertThat(buy.restingOrderId(1)).isEqualTo(2);
    assertThat(buy.restingOrderClientId(1)).isEqualTo(100);
    assertThat(buy.remainingQty()).isEqualTo(100L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.findOrder(3)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(1_999_800);
    assertThat(book.bestAskOrderId()).isEqualTo(2);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
}

@Test
void marketOrderReservesLastResultSlotForTerminalCancel() {
    for (long orderId = 1; orderId <= 17; orderId++) {
        matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
    }
    OrderEvent buy = marketOrder(1_000, 999, Side.BUY, 17);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(16);
    assertThat(buy.resultType(14)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.restingOrderId(14)).isEqualTo(15);
    assertThat(buy.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(buy.failureReason(15))
            .isEqualTo(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED);
    assertThat(buy.remainingQty()).isEqualTo(2L);
    assertThat(book.findOrder(1_000)).isEqualTo(-1);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(16);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(1);
}

@Test
void marketOrderUsesLastResultSlotForAFinalFullFill() {
    for (long orderId = 1; orderId <= 16; orderId++) {
        matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
    }
    OrderEvent buy = marketOrder(1_000, 999, Side.BUY, 16);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(16);
    assertThat(buy.resultType(14)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_FULLY_EXECUTED);
    assertThat(buy.restingOrderId(15)).isEqualTo(16);
    assertThat(buy.remainingQty()).isZero();
    assertThat(buy.isCancelled()).isFalse();
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(1_000)).isEqualTo(-1);
}

@Test
void marketSelfTradeInLastResultSlotDoesNotAppendCancel() {
    for (long orderId = 1; orderId <= 15; orderId++) {
        matcher.matchNew(book, newOrder(orderId, 100 + orderId, Side.SELL, 2_000_000, 1));
    }
    matcher.matchNew(book, newOrder(16, 999, Side.SELL, 2_000_000, 100));
    OrderEvent buy = marketOrder(1_000, 999, Side.BUY, 20);

    matcher.matchNew(book, buy);

    assertThat(buy.resultCount()).isEqualTo(16);
    assertThat(buy.resultType(14)).isEqualTo(OrderEvent.ResultType.RESULT_PARTIAL_EXECUTED);
    assertThat(buy.resultType(15)).isEqualTo(OrderEvent.ResultType.RESULT_SELF_TRADE_CANCELED);
    assertThat(buy.restingOrderId(15)).isEqualTo(16);
    assertThat(buy.restingOrderClientId(15)).isEqualTo(999);
    assertThat(buy.remainingQty()).isEqualTo(5L);
    assertThat(buy.isCancelled()).isTrue();
    assertThat(book.findOrder(1_000)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(2_000_000);
    assertThat(book.bestAskOrderId()).isEqualTo(16);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
}
```


- [ ] **Step 2: Run `OrderMatcherTest` to verify failure**

Run:

```bash
./gradlew test --tests 'com.vampireteeth.trading.OrderMatcherTest' --console=plain
```

Expected: compilation failure or assertion failures because `OrderMatcher` still treats all
orders as limit orders.

- [ ] **Step 3: Implement the staged matcher in `OrderEventProcessor.java`**

In `OrderMatcher`:

- `matchNew(OrderBook book, OrderEvent event)`:

```java
void matchNew(OrderBook book, OrderEvent event) {
    if (!validateNew(book, event)) {
        return;
    }
    matchAgainstBook(book, event, event.quantity());
}
```

- `private boolean validateNew(OrderBook book, OrderEvent event)` checks in order:
  1. `orderType` is `LIMIT` or `MARKET`; otherwise `reject(event, UNSUPPORTED_ORDER_TYPE)` and
     return `false`.
  2. `quantity > 0`; otherwise `reject(event, INVALID_QUANTITY)` and return `false`.
  3. For `LIMIT` only: `book.priceRangeCheck(event.priceTicks(), event.side())`; otherwise
     `event.setPriceRejectedResult(); event.incResultCount();` and return `false`.
  4. `book.findOrder(event.orderId()) != -1L`; otherwise
     `reject(event, DUPLICATE_ORDER_ID)` and return `false`.
  5. Return `true`.

- `matchAgainstBook` computes one effective limit price and passes it to `handleBuy`/`handleSell`:

```java
long limitPrice = event.orderType() == OrderType.MARKET
        ? (event.side() == Side.BUY ? Long.MAX_VALUE : Long.MIN_VALUE)
        : event.priceTicks();
```

- In `handleBuy` and `handleSell`, rename the bound parameter to `limitPrice` and use it only in
  the loop condition. After peeking the head order id/quantity and computing `fillQty`, add the
  market reserve check before mutating the book:

```java
if (event.orderType() == OrderType.MARKET
        && !event.hasResultCapacity(1)
        && fillQty < remaining) {
    break;
}
```

- Replace the trailing residual block in each handler with:

```java
if (remaining > 0 && !selfTradeCancelled) {
    finishRemainder(book, event, orderId, clientId, event.priceTicks(), remaining, Side.BUY); // or SELL
}
```

- Add `private static void finishRemainder(...)`:

```java
private static void finishRemainder(OrderBook book, OrderEvent event, long orderId,
                                    long clientId, long price, long remaining, int side) {
    if (!event.hasResultCapacity()) {
        return;
    }
    switch (event.orderType()) {
        case OrderType.LIMIT -> restResidual(book, event, orderId, clientId, price, remaining, side);
        case OrderType.MARKET -> {
            event.setCancelledResult(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED, remaining);
            event.incResultCount();
        }
        default -> { /* rejected during validation */ }
    }
}
```

- Keep `restResidual` and `matchReplacement` behavior unchanged; `matchReplacement` reuses
  `matchAgainstBook`.

- [ ] **Step 4: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL`; existing limit tests and the new market tests pass.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/OrderEventProcessor.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderMatcherTest.java
git commit -m "add staged matcher and market order matching"
```

---

### Task 3: Modify rejection and cancel behavior for non-limit events

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderEventProcessor.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderModifierTest.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderCancellerTest.java`

**Interfaces:**
- Consumes: `OrderType.LIMIT`, `OrderType.MARKET`, `OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE` from Task 1.
- Produces: `OrderModifier.modify` rejects non-`LIMIT` order types before any book mutation; `OrderCanceller.cancel` ignores `orderType` (no code change to canceller).

- [ ] **Step 1: Write the failing tests**

Add to `OrderModifierTest`:

```java
@Test
void modifyWithMarketOrderTypeRejectsWithoutCancellingTheRestingOrder() {
    matcher.matchNew(book, newOrder(1, 100, Side.SELL, 2_000_200, 100));
    OrderEvent modify = modifyOrder(1, 100, Side.SELL, 2_000_200, 50);
    modify.orderType = OrderType.MARKET;

    modifier.modify(book, modify);

    assertThat(modify.resultCount()).isEqualTo(1);
    assertThat(modify.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(modify.failureReason(0))
            .isEqualTo(OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE);
    assertThat(book.findOrder(1)).isNotEqualTo(-1);
    assertThat(book.bestAskOrderId()).isEqualTo(1);
    assertThat(book.bestAskOrderQuantity()).isEqualTo(100);
}
```

Add to `OrderCancellerTest`:

```java
@Test
void cancelIgnoresOrderTypeAndCancelsByOrderId() {
    book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
    OrderEvent cancel = cancelOrder(1);
    cancel.orderType = OrderType.MARKET;

    canceller.cancel(book, cancel);

    assertThat(cancel.resultCount()).isEqualTo(1);
    assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(book.findOrder(1)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
}
```

- [ ] **Step 2: Run the targeted tests to verify failure**

```bash
./gradlew test --tests 'com.vampireteeth.trading.OrderModifierTest' --tests 'com.vampireteeth.trading.OrderCancellerTest' --console=plain
```

Expected: the new modifier test fails because `OrderModifier` currently treats the market modify as a normal modify (or price check); the canceller test already passes (it documents the required unchanged behavior).

- [ ] **Step 3: Implement the modifier guard**

At the start of `OrderModifier.modify(OrderBook book, OrderEvent event)`, before
`book.findOrder(orderId)`:

```java
if (event.orderType() != OrderType.LIMIT) {
    reject(event, OrderEvent.RejectionReason.UNSUPPORTED_ORDER_TYPE);
    return;
}
```

Do not change `OrderCanceller`.

- [ ] **Step 4: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/OrderEventProcessor.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderModifierTest.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderCancellerTest.java
git commit -m "reject non-limit modify while ignoring order type on cancel"
```

---

### Task 4: MatchingEngine market order API and end-to-end coverage

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/MatchingEngine.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/MatchingEngineTest.java`

**Interfaces:**
- Consumes: `OrderType.LIMIT`, `OrderType.MARKET`, `OrderEvent.orderType` field from Task 1; market matching behavior from Task 2.
- Produces:
  - `public long MatchingEngine.publishOrder(long orderId, long clientId, int symbolId, long priceTicks, long quantity, int side, int action)` (unchanged signature; delegates with `OrderType.LIMIT`)
  - `public long MatchingEngine.publishOrder(long orderId, long clientId, int symbolId, long priceTicks, long quantity, int side, int action, int orderType)`
  - `public long MatchingEngine.publishMarketOrder(long orderId, long clientId, int symbolId, long quantity, int side)`

- [ ] **Step 1: Write the failing `MatchingEngineTest` cases**

Add to `MatchingEngineTest`:

```java
@Test
void marketOrderSweepsAsksThenLogsPartialFillsAndTerminalCancel() {
    engine.publishOrder(1, 100, 0, ticks(200.02), 100, Side.SELL, OrderAction.NEW);
    engine.publishOrder(2, 200, 0, ticks(200.05), 50, Side.SELL, OrderAction.NEW);
    sleep(50);

    engine.publishMarketOrder(3, 300, 0, 200, Side.BUY);
    sleep(50);

    var book = engine.getBook(0);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(book.findOrder(3)).isEqualTo(-1);

    List<String> executions = callsStartingWith("logExecution ");
    assertThat(executions).hasSize(2);
    assertThat(executions.get(0)).contains("orderId=1");
    assertThat(executions.get(1)).contains("orderId=2");
    assertThat(callsStartingWith("logOrderCancelled "))
            .anyMatch(call -> call.contains("orderId=3") && call.contains("reason=8"));
    assertThat(callsStartingWith("logOrderNew "))
            .noneMatch(call -> call.contains("orderId=3"));
}

@Test
void zeroLiquidityMarketOrderLogsSingleTerminalCancel() {
    engine.publishOrder(7, 700, 0, 0, 100, Side.SELL, OrderAction.NEW, OrderType.MARKET);
    sleep(50);

    var book = engine.getBook(0);
    assertThat(book.findOrder(7)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    assertThat(book.bestBid()).isEqualTo(Long.MIN_VALUE);
    assertThat(callsStartingWith("logOrderCancelled "))
            .containsExactly("logOrderCancelled seq=0 orderId=7 reason=8");
    assertThat(callsStartingWith("logExecution ")).isEmpty();
    assertThat(callsStartingWith("logOrderNew ")).isEmpty();
}
```

- [ ] **Step 2: Run `MatchingEngineTest` to verify failure**

```bash
./gradlew test --tests 'com.vampireteeth.trading.MatchingEngineTest' --console=plain
```

Expected: compilation failure because the 8-argument `publishOrder` overload and
`publishMarketOrder` do not exist.

- [ ] **Step 3: Implement the API and event fill**

In `MatchingEngine`:

```java
public long publishOrder(long orderId, long clientId, int symbolId,
                         long priceTicks, long quantity, int side, int action) {
    return publishOrder(orderId, clientId, symbolId, priceTicks, quantity, side, action,
            OrderType.LIMIT);
}

public long publishOrder(long orderId, long clientId, int symbolId,
                         long priceTicks, long quantity, int side, int action, int orderType) {
    long seq = orderRing.next();
    try {
        var event = orderRing.get(seq);
        event.reset();
        event.orderId = orderId;
        event.clientId = clientId;
        event.symbolId = symbolId;
        event.priceTicks = priceTicks;
        event.quantity = quantity;
        event.side = side;
        event.action = action;
        event.orderType = orderType;
        event.seq = seq;
    } finally {
        orderRing.publish(seq);
    }
    return seq;
}

public long publishMarketOrder(long orderId, long clientId, int symbolId,
                               long quantity, int side) {
    return publishOrder(orderId, clientId, symbolId, 0L, quantity, side, OrderAction.NEW,
            OrderType.MARKET);
}
```

- [ ] **Step 4: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/MatchingEngine.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/MatchingEngineTest.java
git commit -m "add market order publish API and end-to-end tests"
```

---

### Task 5: Journal/logging coverage and documentation

**Files:**
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/TradeLoggingHandlerTest.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/JournalReplayerTest.java`
- Modify: `java-low-latency/AGENTS.md`

**Interfaces:**
- Consumes: `OrderEvent.setCancelledResult(byte, long)`, `OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED` from Task 1; existing `TradeLoggingHandler` and `JournalReplayer` behavior.
- Produces: no production change expected; tests pin the journal mapping for reason 8 and docs record the feature.

- [ ] **Step 1: Add the journal-mapping regression tests**

Add to `TradeLoggingHandlerTest`:

```java
@Test
void logsMarketPartialFillsThenTerminalCancellation() throws Exception {
    OrderEvent event = event();
    event.orderType = OrderType.MARKET;
    event.quantity = 250L;
    event.setExecutionResult(2_000_000L, 60L, 101L, 1001L);
    event.incResultCount();
    event.setExecutionResult(2_000_100L, 40L, 102L, 1002L);
    event.incResultCount();
    event.setCancelledResult(OrderEvent.RejectionReason.MARKET_ORDER_UNFILLED, 150L);
    event.incResultCount();

    handler.onEvent(event, 7L, true);

    assertThat(calls).containsExactly(
            "execution seq=7 orderId=101 price=2000000 qty=60",
            "execution seq=7 orderId=102 price=2000100 qty=40",
            "cancelled seq=7 orderId=2001 reason=8");
}
```

Add to `JournalReplayerTest`:

```java
@Test
void replaysMarketUnfilledCancellationReason() throws Exception {
    Path journal = writeJournal("market-cancel.bin", cancel(33L, 7_003L, 8L));

    var out = new StringBuilder();
    new JournalReplayer(out).replay(journal);

    assertThat(out.toString())
            .isEqualTo("type,seq,orderId,priceTicks,quantity,restingOrderId,clientId,reasonCode\n"
                    + "ORDER_CANCELLED,33,7003,,,,,8\n");
}
```

- [ ] **Step 2: Run the targeted tests**

```bash
./gradlew test --tests 'com.vampireteeth.trading.TradeLoggingHandlerTest' --tests 'com.vampireteeth.trading.JournalReplayerTest' --console=plain
```

Expected: PASS. These tests exercise the existing generic `RESULT_CANCELLED` mapping with the
new reason 8; if either fails, fix the event-to-handler wiring rather than changing the journal
format.

- [ ] **Step 3: Update `AGENTS.md`**

Update `java-low-latency/AGENTS.md`:

- In the implementation status table change the `Market orders` row to:
  `| Market orders | Done — OrderType.MARKET sweeps the opposite side with an unbounded effective limit, never rests, and emits a terminal RESULT_CANCELLED(MARKET_ORDER_UNFILLED) for any remainder |`
- In the `OrderEvent` section document `orderType` (`OrderType.LIMIT = 0`, `OrderType.MARKET = 1`), the two new rejection reasons (`UNSUPPORTED_ORDER_TYPE = 7`, `MARKET_ORDER_UNFILLED = 8`), and `setCancelledResult(reason, remaining)`.
- In the matching rules section document the three matcher stages: validation (unknown type, non-positive quantity, limit price range only for `LIMIT`, duplicate id), sweep with effective limit (`Long.MAX_VALUE` for market buys / `Long.MIN_VALUE` for market sells), and remainder (`LIMIT` rests; `MARKET` never rests and cancels with reason 8). Document the one-slot reservation rule for market orders and that `MODIFY` accepts only `LIMIT` while `CANCEL` ignores order type.
- Add the new market-order test files/cases to the Tests section summary.

- [ ] **Step 4: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/test/java/com/vampireteeth/trading/TradeLoggingHandlerTest.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/JournalReplayerTest.java \
        java-low-latency/AGENTS.md
git commit -m "cover market order journaling and document market orders"
```
