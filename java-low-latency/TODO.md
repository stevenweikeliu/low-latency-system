# TODO

## Book snapshotting & recovery

Currently the engine's state exists only in heap memory; the journal is an append-only
event log, not a copy of the book. A crash loses all resting orders and their
price-time priority.

- [ ] **Snapshot format & writing** — periodically serialize each book's full resting
      state (symbolId, minPriceTick, lastAppliedSeq, both sides' price levels with every
      resting order's orderId/clientId/qty in FIFO order) to a durable snapshot file.
- [ ] **Recovery path** — on startup, load the latest snapshot per symbol into a fresh
      `ZeroAllocationOrderBook` (preserving price-time priority), then replay journal
      records from `lastAppliedSeq + 1` to the end and resume accepting orders.
- [ ] **Restart semantics** — define how `seq` continues across restarts, how duplicate
      order ids across restarts are treated, and how journal generations map to snapshots.
- [ ] **Hot-path constraint** — snapshotting must not allocate, do I/O, or block the
      matching thread; serialize at a consistent event boundary / off-thread.
- [ ] Tests: snapshot round-trip, recovery with journal tail replay, restart invariants
      (order index, bitmaps, best-level caches, FIFO priority).

## Real historical trade data & simulation

- [ ] Load real historical trade data downloaded from the internet, rebuild the order book
      from the loaded data, and replay the trades/events for simulation purposes. Define the
      supported input format first: trade prints (timestamp/price/qty) can be replayed as
      aggressor orders but cannot reconstruct full book state; order-level or L2/L3 book data
      is required to rebuild historical depth/FIFO. Also note the current journal records lack
      `side`/`clientId` fields, so replaying our own journal cannot yet reconstruct the book
      without richer records or snapshots.

## Done

- [x] Market orders (`OrderType.LIMIT` / `OrderType.MARKET`, terminal
      `MARKET_ORDER_UNFILLED` cancel, and `MarketOrderBenchmark` with a crossing-limit
      baseline)

## Other candidates (from AGENTS.md / REVIEW_FINDINGS.md)

- [ ] Risk pipeline
- [ ] Configurable wait/idle strategies for non-matching stages; skip no-op logging stage
- [ ] `OrderEvent` heap result storage (defer until logging is the bottleneck)
- [ ] Order-id index / level layout micro-optimizations
