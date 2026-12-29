# Market Order Benchmark Design

## Intent

Add JMH coverage for the new `OrderType.MARKET` matching paths so market-order cost can be
measured and compared against the equivalent crossing limit-order path. The existing
`MatchingEngineBenchmark` / `MatchingEngineEndToEndBenchmark` only exercise limit orders.

## Goals

- Measure market matching directly through `OrderMatcher.matchNew` against a real
  `ZeroAllocationOrderBook` and reused `OrderEvent`.
- Cover the new market paths: single-order full sweep, multi-level sweep, partial fill followed
  by the terminal `MARKET_ORDER_UNFILLED` cancel, empty-book terminal cancel, and the
  result-cap reservation boundary.
- Include an aggressive crossing limit-order baseline for apples-to-apples comparison.
- Keep the benchmark allocation-free in the measured loop and avoid engine/ring/thread noise.
- Fit the existing JMH Gradle configuration (`AverageTime` + `SampleTime`, ZGC, GC/JFR
  profilers) without production code changes.

## Non-Goals

- No engine-level / Disruptor / publish-path market benchmark.
- No changes to `MatchingEngineBenchmark`, `MatchingEngineEndToEndBenchmark`, or
  `MatchingOrderFeed`.
- No production code changes; no new JMH Gradle dependencies or global configuration changes.

## Constraints

- Only JMH source under `src/jmh`; run via `./gradlew jmh -PjmhInclude=MarketOrderBenchmark`.
- Measured benchmark loop must not allocate or perform setup work.
- One `ZeroAllocationOrderBook` per state instance (not per invocation); preload/cleanup happens
  in `@Setup(Level.Invocation)` so it is outside measured timing.
- Resting orders must not share client ids with the incoming market/limit order (self-trade
  prevention) and must use order ids distinct from the aggressor ids (duplicate-id rejection).
- `PriceLevel` capacity (512), per-side level count (4096), and the 16-result cap bound the
  preload layout.

## Approaches

1. **Matcher-level `MarketOrderBenchmark` (chosen).** Direct `OrderMatcher` + reusable book/event,
   per-scenario JMH state with `@Setup(Level.Invocation)` preload/cleanup, batch loop with
   `@OperationsPerInvocation`. Fast, stable, isolates the new matching stages, and lets the
   crossing-limit baseline share the same setup and loop.
2. **Engine-level market feed benchmark.** Adds a market feed and drives the full
   `MatchingEngine` with a completion handler. More realistic publish-to-completion numbers, but
   heavier setup, ring/thread noise, and mixed resting-liquidity accounting; deferred.
3. **Both.** Covers both layers but adds disproportionate benchmark runtime and setup for this
   change.

## Design

- New `MarketOrderBenchmark` in `src/jmh/java/com/vampireteeth/trading/`.
- Shared constants: `BATCH_SIZE = 256`, `MIN_PRICE_TICK = OrderBook.ticks(195.00)`,
  `BASE_PRICE = OrderBook.ticks(200.00)`, resting client `100`, aggressor client `200`.
- Per-scenario `@State(Scope.Thread)` classes own one reusable `ZeroAllocationOrderBook`,
  `OrderMatcher`, and `OrderEvent`, with `@Setup(Level.Invocation)` that:
  - cancels any leftovers from the previous invocation (needed for the cap scenario),
  - inserts `BATCH_SIZE * ordersPerOp` fresh resting sell orders,
  - distributes multi-level preload over distinct valid price levels (e.g., 50-tick steps from
    `BASE_PRICE`, keeping the 2560-level preload inside the 262,144-tick price index window) so
    one market order crosses the requested number of levels.
- Benchmark methods loop `BATCH_SIZE` times, resetting/filling the reused event without
  allocation and calling `matcher.matchNew(book, event)`, with
  `@OperationsPerInvocation(BATCH_SIZE)`; reported time is ns per market/limit order (not per
  fill).
- Scenarios:
  | Method | Preload per op | Incoming order | Expected result |
  |---|---|---|---|
  | `marketOrderSweepsOneAsk` | 1 sell qty 1 | market buy qty 1 | 1 fill, no cancel |
  | `marketOrderSweepsTenLevels` | 10 sells qty 1 at 10 distinct prices | market buy qty 10 | 10 fills, no cancel |
  | `marketOrderPartialFillThenTerminalCancel` | 1 sell qty 1 | market buy qty 2 | 1 partial fill + terminal cancel |
  | `marketOrderEmptyBookTerminalCancel` | none | market buy qty 1 | 1 terminal cancel |
  | `marketOrderLastSlotTerminalCancel` | 17 sells qty 1 | market buy qty 17 | 15 fills + terminal cancel in slot 16 |
  | `limitOrderCrossesOneAsk` | 1 sell qty 1 | limit buy qty 1 at preloaded ask price | 1 fill, no cancel |

- Each benchmark method uses a distinct scenario state; empty-book state performs no preload.
  Price-axis preload for the ten-level case uses at most `BATCH_SIZE * 10 = 2560` distinct
  levels, under the 4096 per-side limit.

## Verification

- `./gradlew compileJmhJava --console=plain` succeeds.
- Reduced JMH smoke run of the new benchmark class (or selected methods) completes with valid
  `ns/op` results and no measured-loop allocation/error.
- Existing `./gradlew test --console=plain` remains green (no production changes).

## What's Left

Exact implementation structure, helper names, and step-by-step verification commands are left
to the implementation plan.
