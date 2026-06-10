# HANDOFF — session 46 (2026-06-10)

**State:** 143 tests green (full test suite passes — BUILD SUCCESSFUL). One commit landed: `e5d4a54`.

**Completed this session:**

### README brought up to date
README was 5 days stale (said "114 tests, one subsystem carved, §2.1 in progress"). Updated to:
- Honest status date: 2026-06-10
- Test count: 143 green
- Live server seam: nine carved subsystems (§2.1–§2.9), all replayDiff PASS 30/30 at 1-core and 4-regions/4-schedCores
- Architecture table: Layer 2 now shows §2.1–§2.9 complete
- §3.3/§3.4 enforcement listed explicitly
- Critical path: item 1 (view.blocks()) ticked as done; next items are block writes + spatial regions

### Two §3.3 tests added to EcsTest
Filled a genuine coverage gap — no test previously verified the opaque-serial guarantee under real parallelism:
1. **`opaqueSystem_runsSerialized_whenParallelPoolIsActive`**: asserts opaque system runs on the caller thread (not a pool thread) even at `setParallelism(4)`. The load-bearing property of the §3.3 porting on-ramp.
2. **`declaredSystems_mayRunOnPoolThreads_whenParallelPoolIsActive`**: complement test confirming the pool IS used for declared systems (two disjoint systems, 20 entities, 4 cores; at least one runs off-caller-thread). Makes the opaque guarantee non-vacuous.

### Analysis: HANDOFF-45 options

**Option 1 (§2.8 explosion oracle restructure — PLAYER_LOADING → FORCED):** Investigated in depth. The restructure is non-trivial due to a 1-tick ticket-processing delay in MC's chunk manager. With PLAYER_LOADING, syncFromMC runs after tickChildren (entities first become accessible during tickChildren via chunkSource.tick()), then the explicit loop ticks them — this ordering guarantees BombDamage is reset to 0 before the explosion. Switching to FORCED (which adds entities to entityTickList) would move the explosion INSIDE tickChildren, before syncFromMC runs, which would wipe the staged BombDamage. A clean FORCED restructure requires either splitting tickChildren or adding a pre-entity-tick sync hook — neither is a small change. **Decision: leave PLAYER_LOADING + explicit loop; it is functionally correct and passing all gates. This is cosmetic cleanup, not a correctness fix.** Deferred indefinitely.

**Option 2 (§3.3/§3.4 groundwork):** Already fully implemented — `Access.OPAQUE`, `validateNoAmbiguities`, `executeSystem` opaque path all existed. Added two tests to prove it.

**Option 3 (§2.9 follow-ups):** None; cactus + void complete.

---

## Next step

**FIRST: do NOT rerun tests — source hasn't changed since the last commit.**

**Option 1: Block writes via `Commit`**
The next item on the critical path (README). Allow ECS systems to stage block-state writes that commit back to the real `Level`. Design: a `CommitBuffer.setBlock(BlockPos, blockStateId)` op, applied in `applyToMC` via `level.setBlock(pos, state, flags)`. Requires:
1. Adding `setBlock` to `CommitBuffer` and `View` (or a separate `BlockView`).
2. `applyToMC` draining the block write ops.
3. A discriminating unit test: a system that sets a block; verify `level.setBlock` is called.
No server runs required for the unit test; replayDiff required to verify an actual carved scenario.

**Option 2: Spatial regions**
Replace `entityId % numRegions` sharding with chunk-ownership-based region assignment. Enables dynamic split/merge and true disjoint chunk sets.
1. `LatticeServer.regionFor(entityId)` must use the entity's chunk position, not entity ID.
2. `syncFromMC` re-partitions entities when they cross region boundaries (repartition logic already exists in `LatticeServer` — see `spatialThreadB_repartitionMethod_migratesEntities` test).
3. Discriminating test: two entities in different chunks → route to different regions; one crosses a boundary → repartitions correctly.
Design: DECISIONS.md §2026-06-05 "True disjoint chunk sets require spatial regions (4b.4(b))".

**Option 3: Phase 7 PoC scaling**
Run the PocBenchmark / PocArenaTest at 10k entities and verify MSPT vs core count curves look right (flat hash = thesis proven). This is pure src/ work — no server changes needed. The benchmark infrastructure already exists (`PocBenchmark.java`, `runBenchmark` Gradle task).

---

## Critical invariants (do not break)

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- **Oracle entities are invisible to `getAllEntities()` at tick 1** (spawned during tick 1 before chunkSource.tick() updates chunk status; accessible from tick 2). Nothing is synced/ticked/damaged at tick 1.
- **Carved movement floor model is WORLD_SURFACE-heightmap-based** — oracle items must rest on integer surfaces.
- **`syncCactusContact` is AABB-based** (deflate 1e-5), NOT floor(pos). Vanilla never damages noPhysics entities.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays in `ecs` (MC-free). Never put `BlockState` through `View`.
- `blockStateId` is opaque: callers compare IDs, never interpret numerics.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `seedAgeOnce()` / `seedFireTicksOnce()` / `seedHealthOnce()` / `seedPickupDelayOnce()`: seeded from MC ONCE per entity lifetime; ECS owns the value afterwards.
- `PhaseScheduler.precomputeMatchingEntities`: filter by reads only (not writes).
- `FluidStatus` synced per-tick; `BombDamage` and `CactusContact` reset every tick in `seedHealthOnce` then overridden by staging/sync.
- FRICTION_AIR = 0.98F (float) for vx/vz; FRICTION_Y = 0.98 (double) for vy.
- `HealthSystem` in Phase.INPUT, `FireSystem` in Phase.AI — separate phases required (§3.4).
- **HealthSystem lava-priority rule:** FluidStatus.LAVA → 4 HP lava damage (skips fire check).
- **ChunkedView pre-filter invariant:** all components declared in `ACCESS.reads()` must be present on ALL entities → seed `FluidStatus(NONE)`, `BombDamage(0)`, `CactusContact(false)`.
- Fire/lava/explosion/cactus/void guards in patches 0011–0015; oracle scenario in 0016.
- `LatticeServer.stageBombDamage` is GlobalTickThread-only.
- Health sync in `applyToMC`: discard + `store.kill()` when health ≤ 0; void kill checks `pos.y() < level.getMinY() - 64` (patch 0015 guard prevents vanilla discard).
- **Opaque systems always run serial on the caller thread, even at parallelism > 1 (§3.3).** This is the porting on-ramp guarantee and is now tested by `opaqueSystem_runsSerialized_whenParallelPoolIsActive`.
- **Debugging a replayDiff mismatch: run `./gradlew replayDiff -Dlattice.hashVerbose=true`** and diff the `[LatticeV]` lines in `build/replayDiff/{vanilla,carved}.log`.
