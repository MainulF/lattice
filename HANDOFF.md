# HANDOFF — session 47 (2026-06-10)

**State:** 154 tests green (full suite — BUILD SUCCESSFUL). Source changed this session (block-write path + spatial chunk-ownership); tests were run. Not yet committed at time of writing — two milestones landed: critical-path items 2 (block writes) and 3 (spatial regions, core mechanism).

## Completed this session — Part 2: Spatial regions / chunk ownership (critical-path item 3)

Replaced `entityId % numRegions` identity sharding with **deterministic chunk-ownership assignment**, reusing the proven `repartitionByPosition` component-migration path (so the seed-once "ECS owns the value" invariant survives migration).

**Files changed (`LatticeServer.java`):**
- `int regionForChunk(int chunkX, int chunkZ)` — pure, deterministic chunk→region (fibonacci-hash stripe mod numRegions). Whole-chunk ownership: a chunk is never split across regions. `numRegions==1` → always 0.
- `void repartitionBySpatialChunk()` — repartitions all entities by their `Position`'s chunk (`floor(pos)>>4`, MC-free) via `regionForChunk`, delegating to `repartitionByPosition` (full component migration + routing-map rebuild).
- `LatticeServerTest.java` — 3 new tests: `regionForChunk_isPureAndOwnsWholeChunks`, `repartitionBySpatialChunk_routesByChunkOwnership` (distinct chunks → owning region; same chunk → same region), `repartitionBySpatialChunk_migratesEntityOnChunkCrossing`.

**Design fit:** README critical-path item 3; §1.6 (boundaries change scheduling, never results — so existing hash-flatness gates pass for any partition). This is the *mechanism* (assignment + migration). NOT yet done: driving `repartitionBySpatialChunk()` automatically each tick from the server loop, a replayDiff spatial gate, and dynamic split/merge on top.

### Spatial regions — how to extend
- **Auto-drive:** call `repartitionBySpatialChunk()` between ticks (after `applyToMC`, before next `syncFromMC`), exactly as the existing spatial tests call `repartitionByPosition`. Do NOT bury it inside `syncFromMC` — that fights the per-region block-snapshot capture ordering (snapshots are captured by `regionFor(id)` before positions are written). Repartition must run when Positions are settled and snapshots aren't mid-capture.
- **First tick:** new entities have no store entry → `defaultRegionFor` (`id%N`) routes them until the first repartition migrates them spatially. Matches how spatial tests already bootstrap.
- **Locality:** `regionForChunk` is a hash stripe (no spatial locality). Folia-style contiguous-chunk regions (to cut cross-region messaging) is a future tuning of this one function; correctness is unaffected (determinism holds for any partition).

---

## Completed this session — Part 1: Block writes via `Commit` (critical-path item 2)

The `Commit.setBlock` → `Level.setBlock` write path, the second item on the README critical path. Kernel stays MC-free; the opaque palette ID crosses the `ecs` boundary, and only `LatticeServer` (the MC-aware host) translates it back to a `BlockState`.

**Files changed:**
- `ecs/Commit.java` — new `void setBlock(BlockPos pos, int blockStateId)`. Documents: opaque ID space (same as `BlockSource.blockStateId`), staged thread-locally, applied after the **whole tick** (not phase-end — block reads come from the frozen snapshot, so a staged write is never observed this tick), deterministic `(priority, systemId, pos)` order, last-writer-wins per position, region-local only.
- `ecs/CommitBuffer.java` — `BlockSetOp(systemId, priority, pos, blockStateId)` record + list + `setBlock` override (ungated, like `enqueueBlockUpdate`) + `blockSets()` accessor.
- `ecs/PhaseScheduler.java` — `pendingBlockWrites` accumulator (cleared at tick start, filled in `applyCommits` step 6 across all phases/cascade), new public `drainBlockWrites()` that sorts by `(priority, systemId, pos)` and maps to the public `BlockWrite` record.
- `ecs/BlockWrite.java` — **new** public record `(BlockPos pos, int blockStateId)`. The host-facing drained shape; needed because `CommitBuffer` is package-private and `LatticeServer` lives in a different package.
- `LatticeServer.java` — `applyToMC` now captures `level` from the entity iterable and calls new private `applyBlockWrites(level)`: drains each region's scheduler and calls `level.setBlock(new net.minecraft.core.BlockPos(...), Block.stateById(id), Block.UPDATE_ALL)`. No-op when no level / no writes.
- `BlockWriteTest.java` — **new**, 6 tests: stagedSetBlock_isDrainedToHost, drainBlockWrites_clearsBuffer, noSetBlock_drainsEmpty, blockWrites_areDeterministicallyOrdered_byPriority, sameSystemSamePosition_lastCallAppliesLast, blockWrites_accumulateAcrossPhases.

**Design fit:** §2.1 says block *writes* go through `Commit`; §1.2 deterministic total order. Mechanism complete + unit-tested MC-free. The MC-aware half (`applyBlockWrites`) is wired but not yet exercised by a carve — same status as `stageBombDamage` before §2.8 had a scenario.

### Known characteristics / limits (read before extending)
- **`setBlock` is NOT access-gated.** Block writes aren't part of the `Access` reads/writes contract (that's component-level). Two declared systems can both write the same position without a §3.4 conflict error; determinism is preserved by the `(priority, systemId, pos)` sort + last-wins, not by ambiguity rejection. If block-write conflicts ever need to be a build error, `Access` must grow a block-write axis. Documented as future work.
- **Parallel-mode gotcha:** a declared system with empty `reads()` and **no matching entities** is skipped under `parallelism>1` (entity-range fan-out: `m==0` → `continue` in `runPhaseParallel`). A pure block-writer that touches no entities therefore won't run in parallel mode. Real block-writing systems read *something* (a block-entity/position component), so they fan out fine. The `BlockWriteTest` uses empty-access systems and runs serial (default parallelism=1) — correct for the kernel test; don't naively copy it into a parallel test.

## Next step

**FIRST: do NOT rerun tests unless you changed source — `git diff --stat HEAD src/` first.** 154 is the green count.

**Option A — Block-write carve + replayDiff (finishes critical-path item 2 end-to-end):**
Find a vanilla item-entity-adjacent block mutation to shadow through `Commit.setBlock`, or introduce a synthetic carved system gated by a new `-Dlattice.blockWriteCarved` flag and add a replayDiff scenario patch (next free patch number after 0016). This is the only way to prove the `applyBlockWrites` half against vanilla bit-for-bit. Non-trivial: needs a vanilla behavior that places/changes a block deterministically within chunk 0.

**Option B — Auto-drive spatial regions + replayDiff gate (finishes item 3 end-to-end):** Wire `repartitionBySpatialChunk()` into the server loop (between `applyToMC` and next `syncFromMC` — see "how to extend" above), then add a replayDiff scenario that uses spatial assignment and asserts the carved hash still matches vanilla at N regions. This proves chunk-ownership routing on a live server, not just unit tests.

**Option C — Phase 7 PoC scaling:** Run `PocBenchmark`/`PocArenaTest` at 10k entities, verify MSPT-vs-core curves + flat hash. Pure src/, no server. Infra exists (`PocBenchmark.java`, `runBenchmark`).

## Critical invariants (unchanged — do not break)

- Block writes apply **after the whole tick**, never observed by same-tick block reads (which come from the frozen `RegionBlockSnapshot`). Order: `(systemPriority, systemId, pos)`, last-wins per position.
- `BlockWrite` is the only public drained type; `CommitBuffer`/`BlockSetOp` stay package-private (`ecs`). Opaque ID translated to `BlockState` only in `LatticeServer.applyBlockWrites`.
- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- Oracle entities invisible to `getAllEntities()` at tick 1; accessible from tick 2.
- Carved movement floor model is WORLD_SURFACE-heightmap-based.
- `syncCactusContact` is AABB-based (deflate 1e-5), NOT floor(pos).
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays in `ecs` (MC-free). Never put `BlockState` through `View`. `blockStateId` opaque.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- seed*Once() seeded from MC ONCE per entity lifetime; ECS owns the value afterwards.
- `PhaseScheduler.precomputeMatchingEntities`: filter by reads only (not writes).
- `FluidStatus` synced per-tick; `BombDamage`/`CactusContact` reset every tick in `seedHealthOnce` then overridden.
- FRICTION_AIR = 0.98F (float) vx/vz; FRICTION_Y = 0.98 (double) vy.
- HealthSystem in Phase.INPUT, FireSystem in Phase.AI — separate phases required (§3.4).
- HealthSystem lava-priority: FluidStatus.LAVA → 4 HP, skips fire check.
- ChunkedView pre-filter: all `ACCESS.reads()` components present on ALL entities → seed `FluidStatus(NONE)`, `BombDamage(0)`, `CactusContact(false)`.
- Opaque systems always run serial on the caller thread, even at parallelism>1 (§3.3).
- Debug a replayDiff mismatch: `./gradlew replayDiff -Dlattice.hashVerbose=true`, diff `[LatticeV]` lines in `build/replayDiff/{vanilla,carved}.log`.
