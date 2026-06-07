# HANDOFF — session 43 (2026-06-07)

**State:** 141 tests green. Two commits landed this session. `replayDiff` unaffected (no new oracle scenarios).

**Completed this session:**

### Commit: §2.8 ECS side (session 42 backlog)
- Ran `./gradlew test` to confirm 141 green (session 42 left source changes un-committed).
- Committed: `BombDamage` component, `HealthSystem` explosion branch, 2 new oracle tests, `LatticeServer.seedHealthOnce` seeding `BombDamage(0)`.

### Commit: §2.8 host staging (steps 1 + 2 of 3)
1. **Patch 0013** (`ServerExplosion.java`): guard `entity.hurtServer(explosion, ...)` for `ItemEntity` when `HEALTH_CARVED`; call `LatticeServer.stageBombDamage(entity.getId(), (int) blastDamage)` instead. Blast damage from `getEntityDamageAmount` is computed once and either staged (carved) or passed to `hurtServer` (vanilla).
2. **`LatticeServer.stageBombDamage(long, int)`** (static, GlobalTickThread-only): accumulates blast damage additively in the correct region's store. Uses a `volatile static INSTANCE` registered at construction, cleared in `close()`. Null-guarded.
3. **`seedHealthOnce` reset fix**: `BombDamage(0)` is now reset every tick (like `FluidStatus`), NOT seed-once. This prevents staged blast damage from the previous tick carrying over.
4. **Oracle guard fix** (`MinecraftServer.java`): `syncFromMC`/`applyToMC` call-site guards now include `HEALTH_CARVED`, so the BombDamage-reset path runs even when only `healthCarved` is set (without `movementCarved`/`ageCarved`/`pickupCarved`).

**§2.8 remaining gap — explosion oracle (step 3) — DEFERRED:**
The discriminating `replayDiff` oracle for explosions requires restructuring the headless oracle. Root cause: the oracle ticks entities in an explicit `tickNonPassenger` loop AFTER `coordinator.tick()`, so an explosion staged during entity ticking would be one tick behind the ECS health read. On a real server, `tickChildren` ticks entities INSIDE `vanillaTick.run()` (before ECS runs), so the real-server path is already correct.

**Required oracle restructure** (cannot verify without `./gradlew replayDiff`):
1. Change `latticeInitScenario()` from `addTicketWithRadius(PLAYER_LOADING, ...)` to `updateChunkForced(spawnChunk, true)` — FORCED ticket puts entities in the `entityTickList`, so `tickChildren` ticks them automatically.
2. Remove the explicit `tickNonPassenger` loop (entities are now ticked inside `tickChildren`, inside `vanillaTick.run()`, BEFORE `coordinator.tick()`).
3. Add PrimedTnt with fuse=1 near the items in `latticeInitScenario()` so it explodes at tick 2 (inside `tickChildren`), staging `BombDamage` before the ECS tick.
4. Confirm existing movement/fire/lava `replayDiff` gates still pass (movement carve is guarded in `tickNonPassenger` → ECS handles it → same result regardless of ticking order relative to ECS).

**§3.2 cross-region message bus — CONFIRMED COMPLETE:**
`KtLightingSystemTest.ktLightingSystem_crossRegionEquivalentToIntraRegion` pins §1.6: a cross-region light-propagation message produces outcome-identical results to intra-region execution (serial and parallel). This milestone is done.

---

## Key files changed this session
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (static INSTANCE + stageBombDamage + BombDamage reset fix + HEALTH_CARVED oracle guard fix)
- `patches/server/0013-feat-2.8-explosion-carve-guard-ItemEntity-blast-dama.patch` (new)
- `work/server/net/minecraft/world/level/ServerExplosion.java` (guard + staging call)
- `work/server/net/minecraft/server/MinecraftServer.java` (oracle guards include HEALTH_CARVED)

---

## Next step

**FIRST: do NOT rerun tests — source hasn't changed since the last commit.**

**§2.8 explosion oracle** (if `./gradlew replayDiff` is runnable):
Execute the oracle restructure spec above. Test that the existing gates (movement/fire/lava) still PASS before adding the explosion scenario. Add PrimedTnt to `latticeInitScenario()`; confirm item destroyed same tick in vanilla and carved; comment out HealthSystem explosion branch → FAIL.

**OR: next carve (§2.9 cactus / void damage)**
Both are simple variants of the §2.8 explosion pattern:
- **Cactus**: `Entity.hurt()` path with `DamageSource.cactus()` → `ItemEntity.hurtServer(cactus, 1.0F)`. Guard under `HEALTH_CARVED`; no new ECS component needed (fixed 1 HP, same as fire tick damage). No staging required — the HealthSystem can compute it from a new `CactusContact` boolean component synced per-tick like `FluidStatus`. Simpler than explosion.
- **Void**: `Entity.checkBelowWorld()` → discard. Could be an ECS component `BelowWorld(boolean)` or just extend `HealthSystem` with an instant-kill branch.

**OR: begin §3 kernel groundwork**
§3.3 enforcement gradient + §3.4 scheduler conflict detection (static access-set conflict graph). Requires no new carves but advances the mod-facing API.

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
- **ChunkedView pre-filter invariant:** all components declared in `ACCESS.reads()` must be present on ALL entities. Current resolution: seed `FluidStatus(NONE)`, `BombDamage(0)` on all ItemEntities when `HEALTH_CARVED`.
- Fire damage guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity (patch 0011).
- Lava damage guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity (patch 0012).
- Explosion damage guarded in ServerExplosion.java under `HEALTH_CARVED` for ItemEntity (patch 0013). Staged via `LatticeServer.stageBombDamage()` on GlobalTickThread.
- **BombDamage is per-tick staged, reset every tick in `seedHealthOnce`** (like `FluidStatus`). Staging happens during `vanillaTick.run()`; ECS reads it in `coordinator.tick()`. In the headless oracle, the explicit `tickNonPassenger` loop runs AFTER `coordinator.tick()`, so explosion staging from entity ticking is one tick late — deferred to oracle restructure.
- **`LatticeServer.stageBombDamage` is GlobalTickThread-only** — called during `vanillaTick.run()` before `coordinator.tick()` fans out. No synchronisation.
- Health sync in `applyToMC`: discard + `store.kill()` when health ≤ 0.
