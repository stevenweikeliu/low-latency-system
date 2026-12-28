# Market Orders Design

## Intent

Support market orders: orders that execute immediately against the opposite side of the book
at the best resting prices, with no limit price, and never rest. The design also introduces an
explicit order-type dimension so future order types (IOC, FOK, post-only, stop variants) can be
added without new matching loops, new order-book state, or action-specific API sprawl.

Confirmed behavior from the design conversation:

- An explicit order-type flag is used (not a sentinel price).
- A partially filled market order produces one result slot per fill plus a terminal
  `RESULT_CANCELLED` slot for the unfilled remainder.
- A fully filled market order ends with `RESULT_FULLY_EXECUTED` and no terminal cancel.
- A market order with no executable liquidity produces a single terminal `RESULT_CANCELLED`
  carrying the full quantity as remaining.
- Self-trade prevention keeps today's behavior: stop the sweep, emit
  `RESULT_SELF_TRADE_CANCELED`, drop the residual; no second cancel result.

## Goals

- Add market orders for `NEW` actions on both sides of the book.
- Give orders an explicit `orderType` (`LIMIT` default, `MARKET`) that is orthogonal to
  `OrderAction`.
- Make matching stages explicit — validation, price-bound sweep, remainder handling — so new
  order types plug into those stages.
- Keep the matching path single-threaded, allocation-free, lock-free, and free of I/O.
- Preserve every existing limit-order rule, result ordering, journal mapping, and benchmark
  behavior.
- Make every terminal outcome observable through result slots and the journal.

## Non-Goals

- No IOC/FOK/post-only/stop orders in this change (the structure must make them easy later).
- No market-to-limit conversion, price collars, or price protection.
- No modify-to-market (market order type on `MODIFY` is rejected; `CANCEL` ignores order type).
- No new book methods or resting market orders: market orders never enter a `PriceLevel` or the
  order index.
- No new journal message type; executions reuse `ORDER_EXECUTED` and the terminal cancel reuses
  `ORDER_CANCELLED` with a new reason code.
- No change to the result-slot layout or the 16-slot cap.
- No change to `MatchingOrderFeed`, benchmarks, or limit-path performance claims beyond keeping
  them working.

## Constraints

- Zero per-order allocation on the matching path; no `double`, no `String` in hot path.
- Book mutations must correspond to a recorded result. The result cap must stop matching before
  an unrecordable mutation.
- Every result writer initializes every field its consumers read, because result slots are
  reused off-heap.
- Trade price is always the resting order's price.
- Self-trade prevention, duplicate-active-id rejection, and result-cap semantics remain
  consistent with limit orders.
- Unknown order types are rejected (fail closed), not silently treated as `LIMIT`.
- Result cap for market orders reserves one slot for the terminal cancel; the last single slot
  may only be used by a fill that fully completes the order (or by the terminal cancel). A
  self-trade result in the last slot is also terminal and needs no extra cancel.

## Approaches

1. **Explicit `orderType` + staged matcher (chosen).** Add a small `OrderType` constants class
   and an `orderType` field to `OrderEvent`. Split `OrderMatcher`'s flow into:
   `validateNew` → sweep with an effective limit price → `finishRemainder` (limit rests; market
   emits terminal cancel). The existing buy/sell fill loops are shared unchanged by computing
   one effective limit price per order (`Long.MAX_VALUE` for market buys, `Long.MIN_VALUE` for
   market sells). This keeps the limit hot path branch-light and makes future order types
   additive.
2. **Price sentinels (`Long.MAX_VALUE`/`Long.MIN_VALUE`).** Smaller diff, but leaks magic values
   into API callers, price validation, journal summaries, and future order types; a caller could
   accidentally pass a sentinel as a limit. Rejected.
3. **Separate market matching path / market action.** Duplicates the matching loop, adds a new
   `OrderAction`, and couples order type to action; future order types would multiply paths.
   Rejected.

## Design

### Order type and API

- New public `OrderType` constants class alongside `Side` and `OrderAction`:

  ```java
  public final class OrderType {
      public static final int LIMIT = 0;
      public static final int MARKET = 1;
      private OrderType() {}
  }
  ```

- `OrderEvent` gains ingress field `int orderType` and getter `orderType()`.
  `reset()` sets `orderType = OrderType.LIMIT`, so reused ring slots never carry a stale type.
- `MatchingEngine`:
  - Existing `publishOrder(orderId, clientId, symbolId, priceTicks, quantity, side, action)`
    delegates to a generalized overload carrying `orderType = OrderType.LIMIT`.
  - Add `publishOrder(orderId, clientId, symbolId, priceTicks, quantity, side, action,
    orderType)` as the single ingress path.
  - Add convenience `publishMarketOrder(orderId, clientId, symbolId, quantity, side)` that
    publishes `NEW` with `priceTicks = 0` and `orderType = OrderType.MARKET`.
- `OrderAction` stays unchanged; action and order type are independent dimensions.
- `CANCEL` operates by resting `orderId` and ignores `orderType`.
- `MODIFY` accepts only `OrderType.LIMIT`; any other order type is rejected with
  `RESULT_REJECTED(UNSUPPORTED_ORDER_TYPE)` before any book mutation.

### Validation and result reasons

- `OrderEvent.RejectionReason` gains:
  - `UNSUPPORTED_ORDER_TYPE = 7`
  - `MARKET_ORDER_UNFILLED = 8`
  (Existing values 1–6 are unchanged because they are written to the journal.)
- `OrderMatcher.matchNew` stages:
  1. **Validate** — reject unknown order type (`UNSUPPORTED_ORDER_TYPE`), reject non-positive
     quantity (`INVALID_QUANTITY`, same rule `OrderModifier` already uses for `NEW`-like
     validation), price-range check only for `LIMIT`, duplicate active `orderId` check
     (`DUPLICATE_ORDER_ID`) for all types.
  2. **Sweep** — compute one effective limit price:
     `LIMIT → event.priceTicks()`, `MARKET → BUY ? Long.MAX_VALUE : Long.MIN_VALUE`.
     Reuse the existing buy/sell loops; a market order's effective limit always crosses any
     valid resting price. Fills still emit execution results at the resting price.
  3. **Finish remainder** — if the sweep stopped on self-trade, do nothing (residual already
     covered by `RESULT_SELF_TRADE_CANCELED`). Otherwise:
     - `LIMIT`: existing `restResidual` behavior (`RESULT_NEW_ORDER` or rejection).
     - `MARKET`: never insert into the book; if `remaining > 0`, emit one terminal
       `RESULT_CANCELLED` written with reason `MARKET_ORDER_UNFILLED` and
       `remainingQty = remaining` (also for zero-fill orders, where `remaining` is the full
       quantity).
  - `matchReplacement` uses the same sweep/remainder stages; in this change it is only reached
    with `LIMIT` because non-limit `MODIFY` is rejected before cancelling the old order.

### Result-cap reservation

- `OrderMatcher` tracks an order-type remainder policy; for `MARKET` it reserves one result slot
  for the terminal cancel.
- Fills proceed while at least two result slots remain (15 fills from a fresh event).
- When only one slot remains, a market fill is allowed only if it would fill the entire
  remaining quantity (emitting `RESULT_FULLY_EXECUTED` and no cancel). Otherwise matching stops
  and the last slot records the terminal `RESULT_CANCELLED`.
- The final slot can also hold a self-trade result, which is already terminal and suppresses a
  second cancel.
- Never mutate the book for a fill that cannot be recorded. If the cap leaves a remainder with
  no slot available (for example on a future path that starts with a used slot), the remainder
  is dropped without mutation; the reservation logic ensures the normal `NEW` market path
  always has a slot for its terminal cancel.

### Event writers and logging

- `OrderEvent` adds a writer for the terminal market remainder that initializes `resultType`,
  `failureReason`, and `remainingQty`/`remainingInitialized`; existing result-slot layout is
  unchanged.
- Existing execution writers already produce `RESULT_PARTIAL_EXECUTED` per non-final fill and
  `RESULT_FULLY_EXECUTED` on the fill that reaches zero remaining.
- `TradeLoggingHandler` already maps `RESULT_CANCELLED` to `logOrderCancelled(sequence,
  orderId, failureReason)`, so `MARKET_ORDER_UNFILLED` journals as an `ORDER_CANCELLED` record
  with reason 8; no handler switch change is needed.
- `JournalReplayer` already prints the numeric reason for `ORDER_CANCELLED`; add a test for
  reason 8 rather than a new format.
- Market orders never journal `ORDER_NEW` because they never rest; their fills journal
  `ORDER_EXECUTED` normally.

### Extensibility seams

- **Order type is data, not control flow:** constants + staged matcher validation/sweep/remainder.
  Adding IOC = limit sweep + cancel remainder; FOK = validation adds a pre-check that
  executable volume covers quantity, then limit sweep (no remainder); post-only = validation
  rejects a crossing limit before any fill.
- **No book changes required:** future non-resting types use the same `OrderBook` API; resting
  type behavior stays in `finishRemainder`.
- **No action sprawl:** `OrderAction` remains `NEW`/`CANCEL`/`MODIFY`.
- **Result/reason extensibility:** `RejectionReason` is a byte of named constants; adding future
  cancel/reject reasons does not change slot layout or journal payload layout.
- **Single publish path:** generalized `publishOrder(..., orderType)` plus a thin convenience
  method; new order types do not add parallel publish methods beyond optional conveniences.
- **Name the exact hooks:** `validateNew`, effective-limit computation, and remainder handling
  are the three places a new order type should need to change; the buy/sell fill loops and
  `PriceLevel`/`OrderBook` stay untouched.

## Testing

- `OrderEventTest`: `reset()` defaults `orderType` to `LIMIT`; market terminal-cancel writer
  initializes reason, type, and remaining quantity; slot-reuse/result-cap behavior.
- `OrderMatcherTest`:
  - market buy and sell sweep multiple levels at resting prices;
  - full fill emits `RESULT_FULLY_EXECUTED` and no terminal cancel;
  - partial fill emits execution(s) then one `RESULT_CANCELLED(MARKET_ORDER_UNFILLED)` with
    `remainingQty`;
  - empty opposite book emits only terminal cancel with full quantity remaining;
  - market orders never enter the book or order index;
  - price-range check is skipped for market orders;
  - duplicate active order id and non-positive quantity rejections;
  - unsupported order type rejection;
  - self-trade stops the sweep and emits `SELF_TRADE_CANCELED` with no extra cancel;
  - result cap: max 15 fills plus terminal cancel, 16th fill allowed only when it fully
    completes the order, no mutation when a fill cannot be recorded.
- `OrderModifierTest`: `MODIFY` with `MARKET` rejected `UNSUPPORTED_ORDER_TYPE` without
  cancelling the existing order; `OrderCancellerTest`/processor confirm `CANCEL` still works
  regardless of event order type.
- `TradeLoggingHandlerTest`: terminal cancel logs `cancelled ... reason=8`; market fill sequence
  logs executions then cancel in order.
- `MatchingEngineTest`: end-to-end `publishMarketOrder` partial fill and zero-liquidity cases,
  no resting order, recorded results/logger calls, and limit-order behavior unchanged.
- `JournalReplayerTest`: `ORDER_CANCELLED` with reason 8 replays with the numeric reason.
- Run full `./gradlew test`.

## What's Left

Exact implementation order, file-by-file edits, and test-first sequencing are left to the
implementation plan.
