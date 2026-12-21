# Order Event Processor Refactor Design

## Intent

Separate action dispatch from matching, cancellation, and modification so each class has one
responsibility. `OrderMatcher` currently owns the action switch plus all three behaviors; this
refactor makes dispatch explicit and keeps each behavior independently testable without changing
matching behavior.

## Goals

- Replace `OrderMatcher`'s all-in-one role with an `OrderEventProcessor` that dispatches by
  `OrderAction`.
- Keep `OrderMatcher` as the pure matching component: NEW-order validation/matching plus a
  reusable matching entry point for modify price/side changes.
- Extract `CANCEL` into `OrderCanceller`.
- Extract unified `MODIFY` into `OrderModifier`, which delegates price/side-change replacement
  matching to `OrderMatcher`.
- Preserve all existing matching, result-slot, journal, and book-mutation behavior.

## Non-goals

- No new order actions, result types, journal messages, or matching rules.
- No new Disruptor handler or pipeline stage.
- No interface/strategy abstraction around the three action collaborators.
- No rewrite of historical plan/spec documents.

## Constraints

- Matching path remains single-threaded, allocation-free, and lock-free.
- Collaborators are package-private `final` classes with no per-order allocation.
- `OrderEventProcessor` is stateless apart from its collaborators and keeps the same
  `process(OrderBook, OrderEvent)` call site in `MatchingEngine`'s matching handler.
- `OrderMatcher` remains shared, not duplicated: `OrderModifier` invokes it after cancelling an
  order whose price or side changed.
- No behavior changes; existing result ordering and logging semantics must remain identical.

## Approaches

1. **Processor with three concrete collaborators (chosen):** `OrderEventProcessor` holds an
   `OrderMatcher`, `OrderCanceller`, and `OrderModifier`, and dispatches with a switch. Simple,
   allocation-free, and matches the existing call path.
2. **Common `OrderActionHandler` interface/strategy lookup:** three implementations selected by
   action. More uniform, but adds an unnecessary interface and indirection for a fixed three-action
   set.
3. **Keep one class and split helper methods only:** does not address the single-responsibility
   concern and leaves action-specific logic coupled in one file.

## Design

```text
OrderEventProcessor.process(book, event)
  NEW    -> OrderMatcher.matchNew(book, event)
  CANCEL -> OrderCanceller.cancel(book, event)
  MODIFY -> OrderModifier.modify(book, event)
              ├── same price/side: update in place or move to tail
              └── price/side changed -> OrderMatcher.matchReplacement(book, event, quantity)
```

- `OrderEventProcessor`: thin action dispatcher; owns one instance of each collaborator.
- `OrderMatcher`: price-range check and buy/sell matching loops for NEW orders, plus
  `matchReplacement` for modify-after-cancel. Self-trade cancellation is tracked locally during
  matching so an earlier `RESULT_CANCELLED` slot does not suppress residual resting.
- `OrderCanceller`: cancel by `orderId`; emits `RESULT_CANCELLED` or rejected
  `ORDER_NOT_FOUND`.
- `OrderModifier`: validates visibility/range/quantity, handles quantity decrease/increase/equal,
  and orchestrates price/side-change cancel-then-match.

`MatchingEngine`'s `OrderMatchingHandler` switches from `OrderMatcher.match` to
`OrderEventProcessor.process`. No other production caller changes.

## Testing

- Split rule tests by responsibility: `OrderMatcherTest` for matching only,
  `OrderCancellerTest`, `OrderModifierTest`, plus `OrderEventProcessorTest` for action dispatch.
- Keep `MatchingEngineTest` as end-to-end coverage for NEW, CANCEL, MODIFY, and rejection paths.
- Full suite must pass with no behavioral changes.

## What's Left

Implementation order and exact file edits are left to the implementation plan.
