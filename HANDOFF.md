# HANDOFF — session 51 (2026-06-12)

**State: COMMITTED and GREEN.** 168 tests, all six replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Tree is clean. Four commits landed this session.

## Commits this session

- `359b6ce` — feat: item-4 step 2 — region-owned chunk storage (applyBlockWrite + beginTick)
- `27497fb` — feat: §2.3 authority flip — Position+Velocity seed-once under MOVEMENT_CARVED
- `022d555` — docs: DECISIONS.md — §2.3 authority flip ADR (Position+Velocity seed-once)
- `8c88f46` — feat: B4 — remove dead isClientSide() guards in ItemEntity.tick()

## What landed

### 1. Item-4 step 2 — region-owned chunk storage (commit 359b6ce)

`RegionBlockSnapshot.applyBlockWrite(bx, by, bz, stateId)` writes a block-state into the
engine's owned section map, creating a fresh all-air `PalettedContainer`-backed section if
the section is not yet owned. `RegionBlockSnapshot.beginTick()` replaces the old `clear()`
call for the tick boundary: owned section data survives across ticks; only the height map
is cleared. `LatticeServer.applyBlockWrites` now calls `snapshot.applyBlockWrite` after
writing to the MC Level, keeping engine storage consistent with what it wrote.

**Oracle:** `RegionBlockSnapshotOwnershipTest`, 5 cases. Written first (4b.0 method).

### 2. §2.3 authority flip — Position + Velocity seed-once (commit 27497fb)

Added `seedPositionOnce` / `seedVelocityOnce` to `LatticeServer` — both package-private,
both guarded by `!stores[ri].has(id, ComponentClass.class)`. The MOVEMENT_CARVED second-pass
of `syncFromMC` now calls these guarded methods instead of the unconditional `syncEntity`.
After the first tick, ECS owns Position and Velocity; subsequent `syncFromMC` re-syncs are
no-ops. `syncEntity` itself remains unconditional — it is the raw spawn/routing path used
by tests and the repartition path.

Also folds in **B3**: `int cachedMinY` field in `LatticeServer`, seeded on first entity seen
in `syncFromMC`. Replaces `item.level().getMinY()` in `applyToMC` void-kill check.

**Oracle:** 3 new tests (168 total):
- `soaAuthority_seedPositionOnce_isNoOpForExistingComponent`
- `soaAuthority_seedVelocityOnce_isNoOpForExistingComponent`
- `soaAuthority_seedOnce_seedsFreshEntity`

**build.gradle.kts:** `tasks.test` now forwards all `lattice.*` system properties to the test
JVM, enabling flag-conditional oracle tests via `./gradlew test -Dlattice.movementCarved=true`.

### 3. B4 — dead isClientSide() guards removed (commit 8c88f46)

`ItemEntity.tick()` had two `!this.level().isClientSide()` guards outside the MOVEMENT_CARVED
block. On a dedicated server `isClientSide()` is always false; these were dead branches with
live `level()` calls. Both replaced with straight-line code (needsSync delta check; AGE_CARVED
age-discard conjunct). Patch 0026 in `patches/server/`.

**B1 (mergeWithNeighbours) and B2 (GameRules read) NOT touched** — deferred; both need their
own oracle tests and MergeSystem design before any changes.

## Gate results (full matrix — all PASS 30/30)

| Command | Result |
|---|---|
| `./gradlew test` | 168 tests GREEN |
| `./gradlew replayDiff` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

## Patches now: 0001–0026

- 0001–0016: original oracle + carve infrastructure
- 0017–0022: explosion oracle + block-write scenario (0022 = bedrock fix)
- 0023–0025: item-4 step 1 (ChunkMap accessor + FULL filter + compile fix)
- 0026: B4 dead isClientSide() guard removal

## Critical invariants (do not break)

- `BlockSource` stays MC-free in `ecs/`. No MC types in `ecs/` package.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `repartitionBySpatialChunk()` AFTER `applyToMC`, BEFORE next `syncFromMC`.
- All oracle fixtures stay in chunk 0 (x=0..15, z=0..15). Chunk 1 not loaded in carved mode.
- NEVER edit `VanillaStateHasher.java` to make a gate pass.
- `latticeVisibleChunkKeys()` MUST filter to `FullChunkStatus.FULL` — sub-FULL triggers deadlock.
- **`seedPositionOnce`/`seedVelocityOnce` MUST use `has()` guard, never unconditional `set`.**
  Removing the guard silently reverts to the pre-flip model — the oracle tests catch this.
- **`syncEntity` stays unconditional.** Used by repartition and tests. Guard lives only in
  `syncFromMC` MOVEMENT_CARVED path.
- **`cachedMinY` seeded before `applyToMC`.** `syncFromMC` runs before `tick()` → `applyToMC`;
  seeding in `syncFromMC` guarantees `cachedMinY != Integer.MIN_VALUE` by applyToMC time.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction. `beginTick()` (not
  `clear()`) is the tick boundary for region-owned snapshots.

## Remaining Level-dissolution scope (honest)

- **B1 — mergeWithNeighbours:** `ItemEntity.tick()` line 176 calls `mergeWithNeighbours()` when
  `isMergable()`. This calls `getEntitiesOfClass(ItemEntity.class, ...)` — a live Level scan.
  Needs a MergeSystem + MergeCandidate cross-region message bus, and its own oracle test before
  any code changes. Estimated: 2–3 sessions.
- **B2 — GameRules freeze:** `LatticeServer.applyToMC` reads `MOB_GRIEFING` from the Level each
  tick. Deferred until `HealthSystem` needs it as an input; at that point it becomes a frozen
  immutable registry entry seeded at world load. Estimated: 1 session when triggered.

## Next steps

1. **Dynamic split/merge** (item 3 remainder) — split/merge mechanism on top of chunk-ownership
   assignment. Needs oracle first. Medium: 3–5 sessions.
2. **Plotting script + region-count sweep** — produce thesis charts from `docs/poc/` CSVs.
   Cheap: 1–2 sessions.
3. **B1 MergeSystem** — MergeCandidate cross-region message bus + oracle. 2–3 sessions.
4. **Deep §2 cleanse** — dissolve `Level`, real entity SoA columns, `PalettedContainer` per
   region fully owned (no fallback to MC chunk reads). Hard: 10–20 sessions.

## Remaining effort estimate

Split/merge: 3–5 · plotting: 1–2 · MergeSystem: 2–3 · deep cleanse: 10–20 · mod loader: 5–10.
**~21–40 sessions to "done".**
