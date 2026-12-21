# Cancel and Modify Orders Design

## Intent

Make resting orders cancelable and modifiable in O(1) without breaking price-time
priority, while keeping the matching path allocation-free and lock-free.

## Goals

- Cancel a resting order by `orderId`, whether it is the head, middle, or tail of its
  price level.
- Support one modify action (`action = 2`) that handles:
  - quantity decrease in place, preserving time priority;
  - quantity increase at the same price/side by unlinking and re-appending the slot to
    the tail, skipping matching because the price is already known not to cross;
  - price or side change by removing the order and submitting the replacement as a new
    order through normal matching; any residual rests at the tail.
- Preserve FIFO order among remaining orders after arbitrary removal.
- Reuse preallocated storage and free slots with no per-order allocation.
- Add explicit result types and a journal message type for order modification.
- Extract side and action constants instead of magic numbers.
- Add a dedicated `OrderList` benchmark.

## Non-goals

- No action 3; the unified modify action is `action = 2`.
- Changing side or price with the same quantity is a valid modify and is treated as
  cancel-and-reinsert.
- No client-id ownership check on cancel/modify; lookup is by symbol book + `orderId`.
- No lazy tombstones, shifting/compaction, or swap-with-tail removal.
- No changes to journal file rotation behavior.

## Constraints

- Matching path must remain allocation-free and lock-free.
- Single matching thread; no synchronization inside `PriceLevel`/`OrderList`.
- Existing public `PriceLevel` behavior and matching rules remain intact.
- Prices remain fixed-point ticks; sides and actions use named constants.
- Active `orderId`s are assumed unique per symbol book; a duplicate `NEW` must not
  overwrite an existing active index entry.

## Approaches considered

1. **Shift on delete** — preserves FIFO but O(n); rejected.
2. **Swap with last slot** — O(1) but moves the tail order ahead of others, breaking
   time priority; rejected.
3. **Tombstones/lazy deletion** — O(1) remove but capacity leaks and head scans degrade
   under churn; rejected.
4. **Intrusive doubly linked slots** — preallocated fixed 512-slot pool, each slot has
   data plus packed `prev`/`next`, with an intrusive free list; chosen.

## Storage design: `OrderList`

Extract order storage from `PriceLevel` into a package-private `final class OrderList`
in `com.vampireteeth.trading`.

- Capacity: 512 slots.
- One `long[] data` sized `512 * 4` (16 KB per level).
- Per-slot words:
  - offset 0: `orderId`
  - offset 1: `quantity`
  - offset 2: `clientId`
  - offset 3: packed links, high 32 bits `prev`, low 32 bits `next`; `-1` is null
- `slotOffset(slot) = slot << 2`.
- State: `head`, `tail`, `freeHead`, `nextUnused`, `count`, `totalVolume`.
- Active list is doubly linked so arbitrary removal and move-to-tail are O(1).
- Free list is singly linked through each free slot's low 32-bit `next` field. Removed
  slots are pushed onto `freeHead`; never-allocated slots are handed out via
  `nextUnused`. Allocation pops `freeHead` first, then `nextUnused`; full returns `-1`.
- `reset()` is O(1): clears `head`, `tail`, `freeHead`, `nextUnused`, `count`, and
  `totalVolume`; stale slot contents are ignored and overwritten on allocation.

Operations:

- `int add(long orderId, long quantity, long clientId)` — allocate and append tail;
  returns slot or `-1`.
- `long remove(int slot)` — unlink active slot, subtract volume, push to free list,
  return removed `orderId`.
- `void updateQuantity(int slot, long newQuantity)` — update field and total volume.
- `void moveToTail(int slot)` — unlink and re-append same slot without freeing; no-op
  if already tail.
- Head peeks/field accessors, `size()`, `isEmpty()`, `totalVolume()`, `reset()`.

`PriceLevel` becomes a thin wrapper over `OrderList` plus `priceTicks`, keeping its
existing public methods and adding package-private slot-level operations needed by
`ZeroAllocationOrderBook`.

## Order index

Each `ZeroAllocationOrderBook` owns a pre-sized Agrona `Long2LongHashMap` mapping
`orderId` to a packed location. The default layout is:

- bits 0..8: slot index (0..511)
- bits 9..21: level-pool index (0..8191)
- bit 22: side

The field widths and shifts are derived from `OrderList.CAPACITY` and the level-pool
capacity using `Integer.numberOfTrailingZeros`, rather than hardcoded `9`, `13`, and
`22`. Changing either power-of-two capacity therefore repositions the fields
automatically and keeps the decode masks consistent; a static initializer rejects
non-power-of-two capacities or layouts that would set the sign bit so `-1` stays a
safe missing-location sentinel. Locations are in-memory lookup values only and are never
journaled or persisted.

Lifecycle:

- Insert resting order: map `orderId` only if insertion succeeded.
- Partial fill / quantity update / move-to-tail: location unchanged.
- Cancel, full fill via matching, or price/side change removal: remove map entry.
- Price/side change: remove old entry, process replacement as new, map residual if it
  rests.
- Duplicate active `orderId` on `NEW` is not indexed over an existing entry.

The map is initialized with a reasonable capacity at book construction; rare rehash
allocation is accepted for now, with a note that strict zero-allocation may later call
for a pre-sized/custom primitive table.

## Action and result contract

Named constants:

- `Side.BUY = 0`, `Side.SELL = 1`
- `OrderAction.NEW = 0`, `OrderAction.CANCEL = 1`, `OrderAction.MODIFY = 2`

### `CANCEL` (action 1)

- Find by `orderId` in the symbol book.
- Found: remove O(1), release level if empty, emit `RESULT_CANCELLED`, log
  `ORDER_CANCELLED` with reason 0.
- Not found: no book change, emit `RESULT_REJECTED` with reason `ORDER_NOT_FOUND = 1`;
  no journal record.

### `MODIFY` (action 2)

After finding the existing order by `orderId`:

| Request vs existing order | Behavior | Results/logs |
|---|---|---|
| Same price and side, lower positive quantity | Update quantity in place; keep priority | `RESULT_MODIFIED` -> `ORDER_MODIFIED` |
| Same price and side, higher quantity | Unlink and re-append to tail of same level; skip matching | `RESULT_CANCELLED` then `RESULT_NEW_ORDER` |
| Same price and side, equal quantity | Reject, no change | `RESULT_REJECTED`, reason `INVALID_QUANTITY = 2` |
| Price or side changed | Remove old order, then run normal `NEW` matching; residual rests at tail | `RESULT_CANCELLED`, then execution result(s), then `RESULT_NEW_ORDER` if residual |
| Order not found | No change | `RESULT_REJECTED`, reason `ORDER_NOT_FOUND = 1` |
| Quantity <= 0 | No change | `RESULT_REJECTED`, reason `INVALID_QUANTITY = 2` |
| New price out of range | Leave old order untouched | `RESULT_REJECTED`, reason `PRICE_OUT_OF_RANGE = 3` |

Rejected operations update only the event result state and write no journal record.

For price/side-change matching, the old `RESULT_CANCELLED` slot must not make the
residual-rest check think the replacement was self-trade-cancelled; matching will track
self-trade cancellation locally rather than relying on `event.isCancelled()`.

### New result and message types

- `OrderEvent.ResultType.RESULT_MODIFIED = 5`
- `OrderEvent.ResultType.RESULT_REJECTED = 6`
- Failure reason constants: `ORDER_NOT_FOUND = 1`, `INVALID_QUANTITY = 2`,
  `PRICE_OUT_OF_RANGE = 3`
- `MessageLayout.MSG_TYPE_ORDER_MODIFIED = 5`
  - 32-byte payload: `seq`, `orderId`, `priceTicks`, `remainingQuantity`
- `TradeLogger.logOrderModified(long seq, long orderId, long price, long quantity)`
- `ZeroAllocationTradeLogger` encodes the new record on the matching thread with the
  same `tryClaim`/`commit` pattern.
- `TradeLoggingHandler` maps `RESULT_MODIFIED` to `logOrderModified`; rejects are not
  journaled.
- `JournalReplayer` accepts type 5 and emits:
  `ORDER_MODIFIED,<seq>,<orderId>,<priceTicks>,<quantity>,,,`

### Result-slot and remaining-quantity fixes

Because cancel-and-replace emits a cancellation result before matching results:

- Guard result-slot writers against `resultCount >= MAX_RESULT_COUNT` so a 17th result
  cannot write past the segment.
- Track remaining quantity correctly across multi-fill matching and log residual
  `ORDER_NEW` only when a residual actually rests, fixing the spurious per-fill
  `logOrderNew` behavior.

## Testing and benchmarks

- `OrderListTest`: FIFO order, arbitrary removal (head/middle/tail), free-list reuse,
  capacity rejection, quantity update, move-to-tail, reset/reuse, total volume and count.
- Update `PriceLevelTest` for delegation.
- `OrderMatcherTest`: cancel found/missing, quantity decrease/increase/equal, price/side
  change with matching and resting residual, out-of-range price, self-trade interaction.
- `MatchingEngineTest`: end-to-end cancel and modify paths, including head/middle/tail
  cancel and priority changes.
- `TradeLoggingHandlerTest`, `JournalReplayerTest`: `ORDER_MODIFIED` encoding/replay and
  no spurious residual logs.
- `OrderListBenchmark`: add tail, remove head/arbitrary, free-list reuse, move-to-tail,
  update quantity, reset, and steady-state remove+add churn.
- `PriceLevelBenchmark` retained as wrapper regression coverage.

## Delivery order

Implement in reviewed increments:

1. `OrderList` + tests + `OrderListBenchmark`.
2. `Side` and `OrderAction` constants refactor.
3. `PriceLevel` delegates to `OrderList`.
4. `OrderBook`/`ZeroAllocationOrderBook` order index and cancel/modify storage operations.
5. New result/message/log support and result/remaining-quantity fixes.
6. `OrderMatcher` cancel/modify semantics and engine/rule tests.
7. Documentation (`AGENTS.md`), full suite, and benchmark verification.

Each increment must pass the full test suite before the next begins.
