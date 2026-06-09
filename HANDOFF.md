# HANDOFF — session 45 (2026-06-09)

**State:** 143 tests green. §2.9 cactus replayDiff oracle COMPLETE — PASS 30/30 at 1-core AND 4-regions/4-schedCores, negative discrimination verified (FAILs at exactly tick 6 with the HealthSystem cactus branch disabled). One commit landed: `4ee805a`.

**Completed this session:**

### §2.9 cactus replayDiff oracle (HANDOFF 44 Option 1) — with a semantics fix

The HANDOFF-44 plan (item spawned *inside* the cactus block, floor(pos)-based contact) was
wrong in two ways, discovered via a tick-2 hash divergence and a new `hashVerbose` diagnostic:

1. **Vanilla items overlapping a collision shape take NO block effects.** An item inside the
   cactus shape gets `noPhysics=true` (`ItemEntity.tick` noCollision check), and
   `Entity.isAffectedByBlocks() = !isRemoved() && !noPhysics` suppresses `entityInside`
   entirely. The vanilla item never died — it was shoved out by `moveTowardsClosestSpace`
   and fell through the world with noPhysics.
2. **Vanilla cactus contact is AABB-based, not floor(pos)-based.** `Entity.checkInsideBlocks`
   fires `entityInside` for every block pos the entity's AABB (deflated 1e-5) intersects;
   `CactusBlock` does not override `getEntityInsideCollisionShape` (default `Shapes.block()`),
   so plain block-pos intersection is the test. The classic "item dies next to a cactus"
   works because the cactus collision shape is inset 1px from the block bounds — the
   neighbor item's box pokes into the *block* without touching the *shape*.

Fixes landed:
- **`LatticeServer.syncCactusContact` rewritten**: enumerates blocks intersecting
  `e.getBoundingBox().deflate(1.0E-5F)` (y-outer/x/z loop order), contact if any is CACTUS.
  Mirrors vanilla semantics exactly. Javadoc documents both failure modes above.
- **Oracle scenario (patch 0016, `MinecraftServer.latticeInitScenario`)**: sand at
  `(floor(sx)+12, groundY-1, floor(sz)+3)`, cactus at groundY above it (z+3 keeps it out of
  the sliding ice items' lane at z+0 — they travel ~17 blocks in +x). Item spawns at
  `(cactusX - 0.09375, groundY, cactusZ + 0.5)`, vel (0,0,0): box pokes 0.03125 into the
  cactus block, clear of the 1px-inset shape. Stationary in both runs (vanilla setPos
  threshold == ECS movSq threshold), 1 HP/tick, health 5 → both runs discard at tick 6.
- **`VanillaStateHasher` diagnostic mode**: `-Dlattice.hashVerbose=true` prints per-entity
  `[LatticeV] id/pos/vel` raw-bit lines (ignored by the replayDiff comparator); forwarded
  through `replayDiff` and `runServer` in build.gradle.kts. Use this FIRST next time a
  replayDiff mismatch appears — it localised this bug in one run.

### Gates run this session
- `./gradlew replayDiff` — PASS 30/30 (1-core)
- `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` — PASS 30/30
- Negative: cactus branch disabled → MISMATCH at exactly line/tick 6 (death tick) → restored
- `./gradlew test` — 143 green

## Key files changed this session
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (syncCactusContact AABB rewrite)
- `src/main/java/io/github/mainulf/lattice/VanillaStateHasher.java` (hashVerbose)
- `build.gradle.kts` (hashVerbose forwarding in runServer + replayDiff)
- `patches/server/0016-feat-2.9-cactus-oracle-scenario-item-rests-beside-ca.patch` (new)
- `work/server/net/minecraft/server/MinecraftServer.java` (scenario, committed in work/server)

---

## Next step

**FIRST: do NOT rerun tests — source hasn't changed since the last commit.**

**Option 1: §2.8 explosion oracle restructure (from HANDOFF 43, still open)**
1. Change `latticeInitScenario()` from `PLAYER_LOADING` to `updateChunkForced(spawnChunk, true)` —
   FORCED ticket adds entities to `entityTickList` so `tickChildren` ticks them automatically.
2. Remove the explicit `tickNonPassenger` loop.
3. Add `PrimedTnt` with fuse=1 near items so it explodes at tick 2.
4. Verify movement/fire/lava/cactus replayDiff gates still pass after the restructure.
Note: freshly-spawned entities are invisible to `getAllEntities()` until tick 2
(`visible=0` in the scenario log) — the whole oracle effectively starts at tick 2.

**Option 2: §3 kernel groundwork**
§3.3 enforcement gradient (`Access.opaque()` → serial-on-global-thread fallback) +
§3.4 scheduler conflict detection (static access-set conflict graph; unresolved intra-phase
conflict = build error). Requires no new carves; pure src/ work, no server runs needed.
Design: lattice-design.md §3.3/§3.4 (lines ~256–271).

**Option 3: §2.9 follow-ups** — none. Cactus + void are done end-to-end.

---

## Critical invariants (do not break)

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- **Oracle entities are invisible to `getAllEntities()` at tick 1** (spawned during tick 1,
  visible from tick 2). Nothing is synced/ticked/damaged at tick 1.
- **Carved movement floor model is WORLD_SURFACE-heightmap-based** — it cannot represent an
  item resting *inside* or *on top of* a partial-height block (cactus = 15/16). Oracle items
  must rest on integer surfaces; cactus contact comes from box overlap while standing beside.
- **`syncCactusContact` is AABB-based** (deflate 1e-5, mirror of `Entity.checkInsideBlocks`),
  NOT floor(pos). Vanilla never damages a noPhysics (shape-overlapping) entity.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each
  entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays in `ecs` (MC-free). Never put `BlockState` through `View`.
- `blockStateId` is opaque: callers compare IDs, never interpret numerics.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `seedAgeOnce()` / `seedFireTicksOnce()` / `seedHealthOnce()` / `seedPickupDelayOnce()`:
  seeded from MC ONCE per entity lifetime; ECS owns the value afterwards.
- `PhaseScheduler.precomputeMatchingEntities`: filter by reads only (not writes).
- `FluidStatus` synced per-tick (not seeded-once); `BombDamage` and `CactusContact` reset
  every tick in `seedHealthOnce` then overridden by staging/sync.
- FRICTION_AIR = 0.98F (float) for vx/vz; FRICTION_Y = 0.98 (double) for vy.
- `HealthSystem` in Phase.INPUT, `FireSystem` in Phase.AI — separate phases required (§3.4).
- **HealthSystem lava-priority rule:** FluidStatus.LAVA → 4 HP lava damage (skips fire check).
- **ChunkedView pre-filter invariant:** all components declared in `ACCESS.reads()` must be
  present on ALL entities → seed `FluidStatus(NONE)`, `BombDamage(0)`, `CactusContact(false)`.
- Fire/lava/explosion/cactus/void guards in patches 0011–0015; oracle scenario in 0016.
- `LatticeServer.stageBombDamage` is GlobalTickThread-only.
- Health sync in `applyToMC`: discard + `store.kill()` when health ≤ 0; void kill checks
  `pos.y() < level.getMinY() - 64` (patch 0015 guard prevents vanilla discard).
- **Debugging a replayDiff mismatch: run `./gradlew replayDiff -Dlattice.hashVerbose=true`**
  and diff the `[LatticeV]` lines in `build/replayDiff/{vanilla,carved}.log`.
