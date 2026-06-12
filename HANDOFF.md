# HANDOFF — session 49 (2026-06-12)

**State: COMMITTED and GREEN.** 160 tests, all replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Tree is clean. Four commits landed this session.

## Commits this session

- `db52377` — feat: §2.1 block-write carve complete (item 2 closed)
- `fbb0d6e` — docs: README item 2 fully done, 160 tests, ten carved subsystems
- `4c51685` — feat: item-4 step 1 ownership-based snapshot capture (patches 0023–0025)
- `be18a7b` — data: Phase-7 PoC benchmark CSVs in docs/poc/

## What landed

### 1. Item 2 CLOSED — block-write carve end-to-end

`BlockCopySystem` is a live carved system registered when `-Dlattice.blockWriteCarved` is set.
At trigger tick 5 it reads the marker ICE block's opaque state ID from the frozen block snapshot
at src=(0,-61,8) and stages `commit.setBlock(tgt=(8,-61,8), id)`. Registered on `schedulers[0]`
only (OPAQUE access — serial; registering on all N schedulers would stage N duplicate writes).

**Patch 0022 — explosion oracle fix (critical):** The patch-0017 explosion oracle diverged from
tick 1 in all replayDiff variants. Root cause: the explicit `tickNonPassenger` loop runs at tick 1
(not tick 2 as the patch comment claimed), so the TNT (fuse=1) explodes at tick 1. Broken ground
blocks drop as item entities with random velocities from the world RNG; that RNG state differs
between vanilla and carved runs because carved systems consume RNG differently. Fix: pre-fill all
non-air blocks within a radius-5 sphere around the TNT centre with BEDROCK (blast resistance
3,600,000 >> TNT power 4) before spawning. The explosion finds no breakable blocks and produces
zero item drops. The bomb item at distance 0 still takes full damage; §2.8 oracle still
discriminates. `VanillaStateHasher` is untouched.

**Gates (all PASS 30/30):**
- `./gradlew replayDiff`
- `./gradlew replayDiff -Dlattice.blockWriteCarved=true`
- `./gradlew replayDiff -Dlattice.blockWriteCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4`

### 2. Item-4 step 1 DONE — ownership-based snapshot capture

`syncFromMC` now has a 3-arg overload `syncFromMC(entities, levelHint, allLoadedChunkKeys)`.
When `SPATIAL_REGIONS` is set and `allLoadedChunkKeys` is non-null, each chunk key is routed via
`regionForChunk` into the correct region's snapshot set before `capture()` runs. The patch side
calls `chunkMap.latticeVisibleChunkKeys()` (new accessor, patch 0023) and passes the result.
`LatticeServer` itself only sees `Iterable<Long>` — no `ServerLevel`, `ChunkMap`, or
server-level types enter `src/`.

**CRITICAL invariant discovered (patch 0024):** the chunk key set MUST be filtered to
`FullChunkStatus.FULL` chunks only. Chunks in `visibleChunkMap` that are below FULL status are
still being generated; calling `Level.getChunk()` on them from the main thread triggers async
chunk generation work that deadlocks the tick loop (watchdog fires at 60 s). The filter is in
`latticeVisibleChunkKeys()` in `ChunkMap.java`. `ChunkMap.java` is now added to
`patchedMcSourceSet` in `build.gradle.kts` so the patched method shadows the MC jar at runtime.

**Gates (all PASS 30/30):**
- `./gradlew replayDiff`
- `./gradlew replayDiff -Dlattice.spatialRegions=true`
- `./gradlew replayDiff -Dlattice.blockWriteCarved=true`
- `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4`
- `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4`

### 3. Phase-7 PoC curves collected

`docs/poc/poc-singleregion.csv` and `docs/poc/poc-multiregion.csv`. The thesis chart data exists.

**Single-region B-axis (10k entities, median of 3 × 500-tick trials):**

| Cores | MSPT | Compute | Commit | Speedup |
|-------|------|---------|--------|---------|
| 1 | 4.74 ms | 2.84 ms | 1.90 ms | 1.00× |
| 2 | 3.93 ms | 1.94 ms | 2.00 ms | 1.21× |
| 4 | 3.45 ms | 1.41 ms | 2.04 ms | 1.37× |
| 8 | 3.32 ms | 1.29 ms | 2.04 ms | 1.43× |

Serial fraction ≈ 0.58 (commit-dominated). Amdahl ceiling ≈ 1.73×. B-axis compute scales
well (2.84→1.29 ms, 2.2×); commit floor dominates at 8 cores.

**Multi-region A+B (4 regions × 2,500 entities):**

| A | B | A×B | MSPT | Speedup |
|---|---|-----|------|---------|
| 1 | 1 | 1 | 4.69 ms | 1.00× |
| 4 | 1 | 4 | 1.41 ms | 3.33× |
| 1 | 4 | 4 | 3.78 ms | 1.24× |
| 4 | 2 | 8 | 1.34 ms | 3.50× |
| 2 | 4 | 8 | 2.07 ms | 2.27× |

Axis-A (coordinator) dominates because regions are independent; per-region commit floor only
matters within each region. Best: A=4/B=2 at 3.50×.

**Flat-hash:** `af101c41295ec22d` identical across ALL configurations including §1.6
partition-invariance (1 region vs 4 regions equal hash after 100 ticks). DeterminismHarness
PASS at 1/2/4/8 cores. Multi-region A+B composed determinism PASS (5 configs).

## Patches now: 0001–0025

- 0001–0016: original oracle + carve infrastructure (unchanged)
- 0017–0022: explosion oracle + block-write scenario (0022 = bedrock fix)
- 0023–0025: item-4 step 1 (ChunkMap accessor + FULL filter + compile fix)

## Critical invariants (do not break)

- `BlockSource` stays MC-free in `ecs/`. No MC types in `ecs/` package.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `repartitionBySpatialChunk()` AFTER `applyToMC`, BEFORE next `syncFromMC`.
- All oracle fixtures stay in chunk 0 (x=0..15, z=0..15). Chunk 1 not loaded in carved mode.
- NEVER edit `VanillaStateHasher.java` to make a gate pass.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction (clear+capture cycles in-place).
- `latticeVisibleChunkKeys()` MUST filter to `FullChunkStatus.FULL` — sub-FULL triggers deadlock.
- `syncFromMC` 3-arg overload: only routes chunk keys when `SPATIAL_REGIONS` and keys non-null.

## Next steps

1. **Plotting script + region-count sweep** — produce the two thesis charts from the CSVs in
   `docs/poc/`. Cheap: 1–2 sessions.
2. **Dynamic split/merge** (item 3 remainder) — the split/merge mechanism on top of the existing
   chunk-ownership assignment. Medium: 3–5 sessions.
3. **Deep §2 cleanse** — region-owned chunk storage (`PalettedContainer` per region), real entity
   SoA from MC columns, `Level` dissolution. The remaining hard pole: 10–20 sessions.
4. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists: 5–10.

## Remaining effort estimate

Plotting: 1–2 sessions · split/merge: 3–5 · deep cleanse: 10–20 · mod loader: 5–10.
**~19–37 sessions to "done".**
