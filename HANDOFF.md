# HANDOFF — session 48 (2026-06-10)

**State:** 155 tests green (BUILD SUCCESSFUL). Source changed this session; tests were run. Committed on `feat/block-writes-spatial-regions`.

## Completed this session — §3 spatial regions auto-drive (critical-path item 3, final wiring)

Wired `repartitionBySpatialChunk()` into the server tick loop, completing item 3 end-to-end.

**Files changed:**
- `LatticeServer.java` — new `SPATIAL_REGIONS` static flag (`-Dlattice.spatialRegions`). Gates auto-drive. Mirrors the existing carved-flag pattern.
- `work/server/net/minecraft/server/MinecraftServer.java` → `patches/0020` — calls `this.lattice.repartitionBySpatialChunk()` after `applyToMC` and before the next `syncFromMC`. Correct ordering: positions committed, snapshots not yet captured. NOT inside `syncFromMC` (fights per-region snapshot capture ordering — this was a documented invariant).
- `build.gradle.kts` — `lattice.spatialRegions` added to pass-through keys in both `runServer` and `replayDiff` `parallelArgs`. Users can now run: `./gradlew replayDiff -Dlattice.spatialRegions=true`.
- `LatticeServerTest.java` — new test `spatialAutoDriver_loopMaintainsChunkOwnership`: exercises the full auto-drive loop (syncEntity → repartitionBySpatialChunk → syncEntity → repartitionBySpatialChunk), verifies entity migrates to owning region after chunk crossing, and position survives migration intact.
- `README.md` — item 3 marked complete, 155 tests, spatial gate documented, honest-status updated to ~35%.

**Patches 0017–0019** were already committed to `work/server` in a prior session but their patch files hadn't been regenerated in the main repo. This session's `rebuildPatches` generated all four (0017–0020) and they were staged and committed.

### Spatial gate limitation (documented in commit message)

The replayDiff oracle only loads chunk (0,0) — all oracle items are in the spawn chunk (chunk 1 is not loaded, per the long-standing invariant). With `regionForChunk(0,0)` returning one fixed region, ALL entities land in that region after repartition. The spatial gate proves auto-drive doesn't corrupt state but does **NOT** exercise cross-region entity routing. A cross-region spatial gate needs entities in multiple loaded chunks, which requires a new oracle scenario that loads chunk 1 — conflicting with the invariant.

---

## Critical invariants (unchanged — do not break)

- `repartitionBySpatialChunk()` runs AFTER `applyToMC`, BEFORE next `syncFromMC`. Never inside `syncFromMC`.
- `SPATIAL_REGIONS` requires at least one carved system to be active (otherwise no entities are in ECS).
- Block writes apply **after the whole tick**, never observed by same-tick block reads (frozen `RegionBlockSnapshot`). Order: `(systemPriority, systemId, pos)`, last-wins per position.
- `BlockWrite` is the only public drained type; `CommitBuffer`/`BlockSetOp` stay package-private (`ecs`).
- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- Oracle entities invisible to `getAllEntities()` at tick 1; accessible from tick 2.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays in `ecs` (MC-free). Never put `BlockState` through `View`.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.

---

## Next steps — choose one

**FIRST: do NOT rerun tests unless you changed source — `git diff --stat HEAD src/` first.** 155 is the green count.

### Option A — Ownership-based snapshot capture (first genuine item-4 step)

Currently `syncFromMC` captures per-region block snapshots by routing entity chunks through `regionFor(entityId)`. When `SPATIAL_REGIONS` is active, this is equivalent to ownership-based capture for entity-occupied chunks. The gap: **empty owned chunks are not captured** (a region that owns a chunk with no entities gets no snapshot for it).

To implement:
1. In `MinecraftServer.java`, when `SPATIAL_REGIONS` is set: iterate loaded chunks via `overworld.getChunkSource()` (find the correct API — `ServerChunkCache` has `chunkMap` or `forEachLoadedChunk`), compute `regionForChunk(cx,cz)` for each, build `chunkKeysByRegion` from loaded chunks instead of (or in addition to) entity chunks.
2. The ECS-side `RegionBlockSnapshot` doesn't need to change — it already takes a `Set<Long>` of chunk keys.
3. This is a pure wiring change in `MinecraftServer.java`, not a kernel change.
4. **Discriminating test**: write a test where a block-writing system writes to an empty chunk — this requires ownership-based capture to find the current block state there. (Hard to unit-test without MC bootstrap; replayDiff is the gate.)

### Option B — Block-write carve + replayDiff (finishes item 2 end-to-end)

Add a carved scenario that exercises `Commit.setBlock` → `applyBlockWrites` → `Level.setBlock` round-trip against vanilla. The scenario needs a vanilla block mutation to shadow:
- Synthetic approach: add a `BlockCopySystem` that reads a marker ICE block's ID from snapshot and copies it under entity 0 at tick 5, replacing GRASS → ICE. Vanilla guard does the same direct `level.setBlock` at tick 5. After tick 5, entity 0 slides at ice friction in both runs → hash matches.
- Requires: `BLOCK_WRITE_CARVED` flag, `BlockCopySystem` class, scenario patch (marker ICE block, vanilla tick-5 guard).

### Option C — Phase 7 PoC scaling (deferred)

Run `PocBenchmark` / `PocArenaTest` at 10k entities, verify MSPT-vs-core curves. Pure src/, no server work.

---

## How long until "done"?

From README's own estimates:
- Item 4 (deeper §2 host cleanse): 10–20 sessions
- Item 5 (Phase 7 PoC): 2–3 sessions
- Item 6 (mod loader): unknown, likely 5–10 sessions

**Total: ~20–35 sessions remaining.** We're at ~35% of the way to a functional mod loader.
