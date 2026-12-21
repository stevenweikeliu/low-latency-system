# PriceLevelPool Extraction Design

## Intent

Extract only the preallocated `PriceLevel` pool mechanics out of `ZeroAllocationOrderBook` so
the book focuses on price indexing, best-level tracking, and order lookup. The refactor must
leave matching behavior, allocation profile, and hot-path performance unchanged.

## Goals

- Add a `PriceLevelPool` class that owns the preallocated `PriceLevel[]`, the free-index queue,
  capacity, and acquire/release operations.
- `ZeroAllocationOrderBook` delegates acquiring, releasing, and fetching levels to the pool.
- Keep the packed-location layout and its derived bit widths consistent with the pool capacity.
- Preserve zero-allocation steady-state behavior on the matching path.

## Non-goals

- Do not move bid/ask price-index arrays, level counts, `BitSet3LevelIndexPriceBook`, or
  best-bid/best-ask caches out of `ZeroAllocationOrderBook`.
- Do not change public `OrderBook` APIs, matching rules, result types, logging, or journaling.
- Do not alter cancel/modify semantics.

## Anti-goals

- No per-order or per-level allocations after construction.
- No locking or synchronization in the pool.
- No behavior change for pool exhaustion or empty-level release.

## Constraints

- Single-threaded matching path; pool operations stay lock-free and allocation-free.
- `PriceLevelPool` capacity is fixed at construction and preallocated in the constructor.
- Existing stackless rejection behavior for a full pool remains unchanged.

## Approaches Considered

1. **Focused `PriceLevelPool` (chosen):** move pool storage, free-index reuse, acquire/release,
   and indexed access into a new class. The book retains all side-specific price indexing,
   counts, bitsets, and best-level caches, and still coordinates metadata updates when a level
   becomes empty.
2. **Full per-side pool/book extraction:** move bid/ask maps, counts, bitsets, and best-level
   caches into the new class. Rejected because it substantially rewrites insert, match, cancel,
   and update paths for this refactor.

## Design

`PriceLevelPool` is a package-private final class in the trading package. It:

- Preallocates `PriceLevel` instances into a `PriceLevel[]` and seeds an `IntArrayQueue` with
  every pool index on construction.
- Exposes `acquire()` returning a free index or `-1` when exhausted, `release(int idx)` that
  resets the level to `priceTicks = 0` and returns the index to the queue, and `get(int idx)`
  for direct level access.
- Exposes its capacity for validation/derived-layout consistency.

`ZeroAllocationOrderBook` keeps the derived `LEVEL_BITS` layout tied to the pool capacity,
delegates level acquisition, retrieval, and release to `PriceLevelPool`, and continues to own
the side price maps, level counts, bitset, and best-level references. `releaseEmptyLevel`
continues to clear book metadata and then calls `pool.release(idx)`.

## Verification

- Add direct `PriceLevelPoolTest` coverage for initialization, acquire order, exhaustion,
  release/reuse, reset-on-release, and indexed access.
- Run the full test suite and confirm `ZeroAllocationOrderBook` tests and benchmarks still
  compile and pass.
- Re-run the targeted allocation-free order-book benchmark to confirm no hot-path regression.
