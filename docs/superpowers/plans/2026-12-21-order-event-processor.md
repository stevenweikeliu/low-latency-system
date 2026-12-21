# Order Event Processor Refactor Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Split action dispatch, cancel, modify, and matching into focused classes without changing matching behavior.

**Architecture:** Rename the all-in-one `OrderMatcher` role to `OrderEventProcessor`, keep `OrderMatcher` as the pure matching component, and add package-private `OrderCanceller` and `OrderModifier` collaborators. `OrderModifier` delegates price/side-change replacement matching to the shared `OrderMatcher`.

**Tech Stack:** Java 25, Gradle Kotlin DSL, JUnit 5 + AssertJ.

**Spec:** `docs/superpowers/specs/2026-12-21-order-event-processor-design.md`

## Global Constraints

- Matching path remains single-threaded, allocation-free, and lock-free.
- Collaborators are package-private `final` classes with no per-order allocation.
- `OrderEventProcessor` is stateless apart from its collaborators and uses `void process(OrderBook book, OrderEvent event)`.
- `OrderMatcher` remains shared, not duplicated: `OrderModifier` invokes it after cancelling an order whose price or side changed.
- No behavior changes: result ordering, book mutations, rejection reasons, and journal logging semantics remain identical.
- No new order actions, result types, journal messages, matching rules, Disruptor handlers, or pipeline stages.
- No interface/strategy abstraction around the three action collaborators and no rewrite of historical plan/spec docs.

## Review Focus

- Unknown action values passed to `OrderEventProcessor.process` must leave both book and event untouched — covered by `OrderEventProcessorTest.ignoresUnknownActionsWithoutChangingTheBookOrEvent`.
- A modify with a price/side change must still rest its residual even though a `RESULT_CANCELLED` slot precedes matching results — covered by `OrderModifierTest.modifyPriceChangeMatchesAndRestsTheResidualAtTheTail`.
- Self-trade cancellation during replacement matching must not rest a residual — covered by `OrderModifierTest.modifyPriceChangeSelfTradeCancelsWithoutRestingAResidual`.
- Cancelling an interior order must preserve FIFO and level volume — covered by `OrderCancellerTest.cancelRemovesAnInteriorOrderPreservingFifo`.
- Rejected cancel/modify operations must not mutate the book — covered by `OrderCancellerTest.cancelRejectsAnUnknownOrder` and `OrderModifierTest.modifyRejectsAnUnknownOrder`.

---

### Task 1: Extract `OrderCanceller`

**Files:**
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderCanceller.java`
- Create: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderCancellerTest.java`
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderMatcher.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderMatcherTest.java`

**Interfaces:**
- Consumes: `OrderBook.cancelOrder(long)`, `OrderEvent.setCancelled()`, `OrderEvent.incResultCount()`, `OrderEvent.setRejectedResult(byte)`, `OrderEvent.RejectionReason.ORDER_NOT_FOUND`.
- Produces: `final class OrderCanceller { void cancel(OrderBook book, OrderEvent event); }`.

- [ ] **Step 1: Write the failing `OrderCancellerTest`**

Create `OrderCancellerTest` with `private final OrderCanceller canceller = new OrderCanceller();`, `ZeroAllocationOrderBook` setup at `ticks(195.00)`, and these three tests (seed resting orders via `book.insertNewOrder(...)`, not via `OrderMatcher`):

```java
@Test
void cancelRemovesARestingOrderAndEmitsCancelled() {
    book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
    OrderEvent cancel = cancelOrder(1);

    canceller.cancel(book, cancel);

    assertThat(cancel.resultCount()).isEqualTo(1);
    assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(cancel.failureReason(0)).isZero();
    assertThat(book.findOrder(1)).isEqualTo(-1);
    assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
}

@Test
void cancelRemovesAnInteriorOrderPreservingFifo() {
    book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
    book.insertNewOrder(2, 200, 2_000_200, 100, 2, Side.SELL);
    book.insertNewOrder(3, 300, 2_000_200, 100, 3, Side.SELL);

    OrderEvent cancel = cancelOrder(2);
    canceller.cancel(book, cancel);

    assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
    assertThat(book.findOrder(2)).isEqualTo(-1);
    assertThat(book.bestAskOrderId()).isEqualTo(1);
    assertThat(book.bestAskLevel().getTotalVolume()).isEqualTo(200);

    book.updateBestAsk(0); // removes head order 1
    assertThat(book.bestAskOrderId()).isEqualTo(3);
}

@Test
void cancelRejectsAnUnknownOrder() {
    book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
    OrderEvent cancel = cancelOrder(99);

    canceller.cancel(book, cancel);

    assertThat(cancel.resultCount()).isEqualTo(1);
    assertThat(cancel.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_REJECTED);
    assertThat(cancel.failureReason(0)).isEqualTo(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
    assertThat(book.findOrder(1)).isNotEqualTo(-1);
    assertThat(book.bestAskOrderId()).isEqualTo(1);
}
```

Use `private static OrderEvent cancelOrder(long orderId)` that creates an event, calls `reset()`, sets `orderId`, and sets `action = OrderAction.CANCEL`.

- [ ] **Step 2: Run the failing test**

Run from `java-low-latency/`:

```bash
./gradlew test --tests 'com.vampireteeth.trading.OrderCancellerTest' --console=plain
```

Expected: compilation failure because `OrderCanceller` does not exist.

- [ ] **Step 3: Implement `OrderCanceller` and delegate to it**

Create `OrderCanceller.java`:

```java
final class OrderCanceller {

    void cancel(OrderBook book, OrderEvent event) {
        if (book.cancelOrder(event.orderId())) {
            event.setCancelled();
            event.incResultCount();
        } else {
            event.setRejectedResult(OrderEvent.RejectionReason.ORDER_NOT_FOUND);
            event.incResultCount();
        }
    }
}
```

In `OrderMatcher.java`, add `private final OrderCanceller canceller = new OrderCanceller();`, replace the `CANCEL` switch body with `canceller.cancel(book, event);`, and remove `handleCancel`. Remove the three moved cancel tests and the now-unused `cancelOrder` helper from `OrderMatcherTest`.

- [ ] **Step 4: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL` with all existing tests passing.

- [ ] **Step 5: Commit**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/OrderCanceller.java \
        java-low-latency/src/main/java/com/vampireteeth/trading/OrderMatcher.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderCancellerTest.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderMatcherTest.java
git commit -m "extract order canceller"
```

---

### Task 2: Separate dispatch, matching, and modification

**Files:**
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderMatcher.java`
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderModifier.java`
- Create: `java-low-latency/src/main/java/com/vampireteeth/trading/OrderEventProcessor.java`
- Modify: `java-low-latency/src/main/java/com/vampireteeth/trading/MatchingEngine.java`
- Modify: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderMatcherTest.java`
- Create: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderModifierTest.java`
- Create: `java-low-latency/src/test/java/com/vampireteeth/trading/OrderEventProcessorTest.java`

**Interfaces:**
- Consumes: `OrderCanceller.cancel(OrderBook, OrderEvent)` from Task 1.
- Produces:
  - `OrderMatcher.matchNew(OrderBook book, OrderEvent event)`
  - `OrderMatcher.matchReplacement(OrderBook book, OrderEvent event, long remaining)`
  - `OrderModifier(OrderMatcher matcher)` and `void modify(OrderBook book, OrderEvent event)`
  - `OrderEventProcessor()` and `void process(OrderBook book, OrderEvent event)`

- [ ] **Step 1: Split the rule tests and add processor dispatch tests**

Transform `OrderMatcherTest` into matching-only coverage: keep the ten existing NEW tests (`restsANonCrossingBuyOrder` through `fillsOrdersAtTheSamePriceInFifoOrder`), update every call from `matcher.match(book, ...)` to `matcher.matchNew(book, ...)`, and remove all cancel/modify tests plus the `cancelOrder`/`modifyOrder` helpers.

Create `OrderModifierTest` with `private final OrderMatcher matcher = new OrderMatcher();`, `private final OrderModifier modifier = new OrderModifier(matcher);`, and the `ZeroAllocationOrderBook` setup. Move these eleven tests from `OrderMatcherTest` unchanged except for calls:

- `modifyLowerQuantityUpdatesInPlaceAndKeepsPriority`
- `modifyHigherQuantityMovesToTailWithoutMatching`
- `modifyEqualQuantityRejectsWithoutChangingTheBook`
- `modifyRejectsAnUnknownOrder`
- `modifyZeroQuantityRejectsWithoutChangingTheBook`
- `modifyNegativeQuantityRejectsWithoutChangingTheBook`
- `modifyOutOfRangePriceLeavesTheOldOrderUntouched`
- `modifyPriceChangeMatchesAndRestsTheResidualAtTheTail`
- `modifyPriceChangeCanFullyExecute`
- `modifySideChangeRunsNormalMatching`
- `modifyPriceChangeSelfTradeCancelsWithoutRestingAResidual`

Use `matcher.matchNew(book, ...)` for seeding orders and follow-up matching, and `modifier.modify(book, modify)` for the modify call. Keep the `newOrder` and `modifyOrder` helpers in `OrderModifierTest`.

Create `OrderEventProcessorTest`:

```java
class OrderEventProcessorTest {

    private final OrderEventProcessor processor = new OrderEventProcessor();
    private ZeroAllocationOrderBook book;

    @BeforeEach
    void setUp() {
        book = new ZeroAllocationOrderBook(ticks(195.00));
    }

    private static OrderEvent order(long orderId, long price, long quantity, int side, int action) {
        OrderEvent event = new OrderEvent();
        event.reset();
        event.orderId = orderId;
        event.clientId = 100;
        event.symbolId = 0;
        event.priceTicks = price;
        event.quantity = quantity;
        event.side = side;
        event.action = action;
        event.seq = orderId;
        return event;
    }

    @Test
    void dispatchesNewOrdersToTheMatcher() {
        OrderEvent event = order(1, 2_000_200, 100, Side.SELL, OrderAction.NEW);

        processor.process(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_NEW_ORDER);
        assertThat(book.bestAskOrderId()).isEqualTo(1);
    }

    @Test
    void dispatchesCancelOrdersToTheCanceller() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent event = order(1, 2_000_200, 100, Side.SELL, OrderAction.CANCEL);

        processor.process(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_CANCELLED);
        assertThat(book.findOrder(1)).isEqualTo(-1);
        assertThat(book.bestAsk()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void dispatchesModifyOrdersToTheModifier() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent event = order(1, 2_000_200, 40, Side.SELL, OrderAction.MODIFY);

        processor.process(book, event);

        assertThat(event.resultCount()).isEqualTo(1);
        assertThat(event.resultType(0)).isEqualTo(OrderEvent.ResultType.RESULT_MODIFIED);
        assertThat(event.remainingQty()).isEqualTo(40);
        assertThat(book.orderQuantity(book.findOrder(1))).isEqualTo(40);
    }

    @Test
    void ignoresUnknownActionsWithoutChangingTheBookOrEvent() {
        book.insertNewOrder(1, 100, 2_000_200, 100, 1, Side.SELL);
        OrderEvent event = order(2, 2_000_200, 100, Side.SELL, 99);

        processor.process(book, event);

        assertThat(event.resultCount()).isZero();
        assertThat(book.bestAskOrderId()).isEqualTo(1);
        assertThat(book.findOrder(1)).isNotEqualTo(-1);
    }
}
```

- [ ] **Step 2: Run the failing tests**

```bash
./gradlew test \
  --tests 'com.vampireteeth.trading.OrderMatcherTest' \
  --tests 'com.vampireteeth.trading.OrderModifierTest' \
  --tests 'com.vampireteeth.trading.OrderEventProcessorTest' \
  --console=plain
```

Expected: compilation failure because `OrderEventProcessor`, `OrderModifier`, and `OrderMatcher.matchNew` do not exist.

- [ ] **Step 3: Make `OrderMatcher` matching-only**

In `OrderMatcher.java`, remove the action switch, `handleModify`, and `reject`. Rename `handleNew` to:

```java
void matchNew(OrderBook book, OrderEvent event)
```

Keep its price-range rejection and `matchAgainstBook(book, event, event.quantity())` call. Add the replacement entry point used after a modify has already cancelled the old order and validated the new price:

```java
void matchReplacement(OrderBook book, OrderEvent event, long remaining) {
    matchAgainstBook(book, event, remaining);
}
```

Keep `matchAgainstBook`, `handleBuy`, and `handleSell` behavior unchanged, including local self-trade tracking.

- [ ] **Step 4: Create `OrderModifier`**

Move the existing `handleModify` logic from `OrderMatcher` into `OrderModifier`:

```java
final class OrderModifier {

    private final OrderMatcher matcher;

    OrderModifier(OrderMatcher matcher) {
        this.matcher = matcher;
    }

    void modify(OrderBook book, OrderEvent event) {
        // Body of the removed OrderMatcher.handleModify, unchanged except the final call.
    }

    private void reject(OrderEvent event, byte reason) {
        event.setRejectedResult(reason);
        event.incResultCount();
    }
}
```

In the price/side-change branch, after `book.cancelOrder(orderId)` succeeds and `event.setCancelled(); event.incResultCount();`, replace the call to `matchAgainstBook(book, event, quantity)` with:

```java
matcher.matchReplacement(book, event, quantity);
```

- [ ] **Step 5: Create `OrderEventProcessor` and update `MatchingEngine`**

Create `OrderEventProcessor.java`:

```java
final class OrderEventProcessor {

    private final OrderMatcher matcher = new OrderMatcher();
    private final OrderCanceller canceller = new OrderCanceller();
    private final OrderModifier modifier = new OrderModifier(matcher);

    void process(OrderBook book, OrderEvent event) {
        switch (event.action()) {
            case OrderAction.NEW -> matcher.matchNew(book, event);
            case OrderAction.CANCEL -> canceller.cancel(book, event);
            case OrderAction.MODIFY -> modifier.modify(book, event);
            default -> { /* ignore unknown actions */ }
        }
    }
}
```

In `MatchingEngine.OrderMatchingHandler`, replace the `OrderMatcher` field with `private final OrderEventProcessor processor = new OrderEventProcessor();` and call `processor.process(book, event);`.

- [ ] **Step 6: Run the full suite**

```bash
./gradlew test --console=plain
```

Expected: `BUILD SUCCESSFUL` with all tests passing.

- [ ] **Step 7: Commit**

```bash
git add java-low-latency/src/main/java/com/vampireteeth/trading/OrderMatcher.java \
        java-low-latency/src/main/java/com/vampireteeth/trading/OrderModifier.java \
        java-low-latency/src/main/java/com/vampireteeth/trading/OrderEventProcessor.java \
        java-low-latency/src/main/java/com/vampireteeth/trading/MatchingEngine.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderMatcherTest.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderModifierTest.java \
        java-low-latency/src/test/java/com/vampireteeth/trading/OrderEventProcessorTest.java
git commit -m "separate order event dispatch, matching, and modification"
```
