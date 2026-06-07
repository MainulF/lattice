# HANDOFF — session 44 (2026-06-07)

**State:** 143 tests green. Three commits landed this session. `replayDiff` unaffected (existing gates still pass).

**Completed this session:**

### §2.9 cactus damage carve (ECS side)
- New `CactusContact(boolean)` component in `ecs/` package.
- `HealthSystem` cactus branch: +1 HP when `CactusContact.value() == true`. Declared as `reads(CactusContact.class)` in ACCESS.
- `LatticeServer.seedHealthOnce()` resets `CactusContact(false)` every tick (like `BombDamage`, not seed-once).
- New `LatticeServer.syncCactusContact(Entity e)`: detects cactus at entity floor position via `blockSnapshots[ri].getBlockState(bx, by, bz).is(Blocks.CACTUS)`. No staging required — position-based sync like `FluidStatus`. Called in `syncFromMC` entity loop after `seedHealthOnce`.
- All existing `HealthSystemTest` entity spawns updated with `CactusContact(false)`.
- Two new oracle tests: `healthSystem_cactusDamage_oneTick`, `healthSystem_cactusDamage_stacksWithFireAndLava`.
- Determinism hash-flat test updated with entity 7 (in cactus every tick).
- **Patch 0014** (`CactusBlock.java`): `entityInside()` returns early for `ItemEntity` when `HEALTH_CARVED`, preventing double-damage. (When `MOVEMENT_CARVED` is set, `applyEffectsFromBlocks()` is already skipped in `ItemEntity.tick()`, so this guard matters for `HEALTH_CARVED`-only configurations.)

### §2.9 void damage carve
- **Patch 0015** (`Entity.java`): `checkBelowWorld()` returns early for `ItemEntity` when `HEALTH_CARVED`. Prevents vanilla from discarding the entity during `vanillaTick.run()` before ECS has a chance to run.
- `LatticeServer.applyToMC`: after writing ECS health, void kill check: `!item.isRemoved() && pos != null && pos.y() < item.level().getMinY() - 64` → `item.discard()` + `stores[ri].kill(id)`. Uses ECS position (post-MovementSystem) for consistency with what `setPos` wrote. `!item.isRemoved()` prevents double-discard when health-kill already fired.
- No new ECS component: void is instant death, not HP drain — handled directly in `applyToMC`.

---

## Key files changed this session
- `src/main/java/io/github/mainulf/lattice/ecs/CactusContact.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/HealthSystem.java` (CactusContact read + branch)
- `src/test/java/io/github/mainulf/lattice/ecs/HealthSystemTest.java` (2 new tests, all spawns updated)
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (syncCactusContact, seedHealthOnce reset, applyToMC void kill)
- `patches/server/0014-feat-2.9-cactus-damage-guard-CactusBlock.entityInsid.patch` (new)
- `patches/server/0015-feat-2.9-void-damage-guard-Entity.checkBelowWorld-sk.patch` (new)
- `work/server/net/minecraft/world/level/block/CactusBlock.java` (guard)
- `work/server/net/minecraft/world/entity/Entity.java` (checkBelowWorld guard)

---

## Next step

**FIRST: do NOT rerun tests — source hasn't changed since the last commit.**

**Option 1: §2.9 cactus replayDiff oracle**
The snapshot approach avoids the §2.8 timing issue entirely. To add a cactus scenario to `latticeInitScenario()`:
- Place sand at `(floor(sx)+12, groundY-1, floor(sz))`, cactus at `(floor(sx)+12, groundY, floor(sz))`.
- Spawn item at `(floor(sx)+12 + 0.5, groundY, floor(sz) + 0.5)` — entity inside the cactus block.
- In vanilla: `tickNonPassenger` → `applyEffectsFromBlocks()` → `entityInside()` → 1 HP/tick.
- In carved: `syncCactusContact` detects cactus → `HealthSystem` applies 1 HP. Guard prevents double.
- The item will move (gravity/noPhysics) so it may only take damage on the first tick before leaving the block. That's fine — the discriminating signal is the health/position hash diverging when HealthSystem cactus branch is commented out.
- Run `./gradlew replayDiff` to verify PASS, then comment out cactus branch → must FAIL.

**Option 2: §2.8 explosion oracle restructure (from HANDOFF 43)**
Required steps (still unresolved from session 43):
1. Change `latticeInitScenario()` from `PLAYER_LOADING` to `updateChunkForced(spawnChunk, true)` — FORCED ticket adds entities to `entityTickList` so `tickChildren` ticks them automatically.
2. Remove the explicit `tickNonPassenger` loop.
3. Add `PrimedTnt` with fuse=1 near items so it explodes at tick 2.
4. Verify movement/fire/lava/cactus/void `replayDiff` gates still pass.

**Option 3: §3 kernel groundwork**
§3.3 enforcement gradient + §3.4 scheduler conflict detection (static access-set conflict graph). Requires no new carves. The conflict graph is the machine-checkable gate that makes races unrepresentable.

---

## Critical invariants (do not break)

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays in `ecs` (MC-free). Never put `BlockState` through `View`.
- `blockStateId` is opaque: callers compare IDs, never interpret numerics.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `seedAgeOnce()`: Age is seeded from MC ONCE per entity lifetime.
- `PhaseScheduler.precomputeMatchingEntities`: filter by reads only (not writes).
- `FluidStatus` synced per-tick (not seeded-once): entities move in/out of fluid each tick.
- FRICTION_AIR = 0.98F (float) for vx/vz; FRICTION_Y = 0.98 (double) for vy.
- `seedFireTicksOnce()`: FireTicks seeded from MC ONCE. After first tick, FireSystem owns countdown.
- `seedHealthOnce()`: ItemHealth seeded from MC ONCE. After first tick, HealthSystem owns it.
- `HealthSystem` in Phase.INPUT, `FireSystem` in Phase.AI — separate phases required (§3.4).
- **HealthSystem lava-priority rule:** FluidStatus.LAVA → 4 HP lava damage (skips fire-damage check).
- **ChunkedView pre-filter invariant:** all components declared in `ACCESS.reads()` must be present on ALL entities. Current resolution: seed `FluidStatus(NONE)`, `BombDamage(0)`, `CactusContact(false)` on all ItemEntities when `HEALTH_CARVED`.
- Fire damage guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity (patch 0011).
- Lava damage guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity (patch 0012).
- Explosion damage guarded in ServerExplosion.java under `HEALTH_CARVED` for ItemEntity (patch 0013). Staged via `LatticeServer.stageBombDamage()` on GlobalTickThread.
- **BombDamage is per-tick staged, reset every tick in `seedHealthOnce`** (like FluidStatus). Staging happens during `vanillaTick.run()`; ECS reads it in `coordinator.tick()`. In the headless oracle, the explicit `tickNonPassenger` loop runs AFTER `coordinator.tick()`, so explosion staging from entity ticking is one tick late — deferred to oracle restructure (see §2.8 oracle restructure above).
- **`LatticeServer.stageBombDamage` is GlobalTickThread-only** — called during `vanillaTick.run()` before `coordinator.tick()` fans out. No synchronisation.
- Health sync in `applyToMC`: discard + `store.kill()` when health ≤ 0.
- **CactusContact synced via block snapshot in `syncCactusContact()`**: checks block at `(floor(x), floor(y), floor(z))`. Reset to `false` every tick in `seedHealthOnce()`, overridden with `true` for entities inside cactus. Cactus guard in `CactusBlock.entityInside()` prevents double-damage (patch 0014).
- **Void kill in `applyToMC`**: checks `pos.y() < level.getMinY() - 64` after writing ECS position. Guard in `Entity.checkBelowWorld()` (patch 0015) prevents vanilla discard during `vanillaTick.run()`.
