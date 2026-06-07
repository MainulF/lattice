# HANDOFF — session 41 (2026-06-06)

**State:** 139/139 tests green. `replayDiff` PASS 30/30 (1-core and 4-region/4-schedCores confirmed from session 40, no source changes since).

**Completed this session:**

### §2.7 lava damage carve

- `HealthSystem.run()` restructured: **lava takes priority over fire**:
  - `FluidStatus.LAVA` → 4 HP lava damage per tick (mirrors vanilla `lavaHurt()`)
  - else `FireTicks > 0 && FireTicks % 20 == 0` → 1 HP fire damage (unchanged from §2.6)
- `Entity.java` patch 0012: guard `lavaHurt()` for `ItemEntity` when `HEALTH_CARVED` — belt-and-suspenders; in the carved path `lavaHurt()` is already unreachable (it lives inside `applyEffectsFromBlocks()` which is suppressed by the `!MOVEMENT_CARVED` guard in `ItemEntity.tick()`). Guard protects the edge case where `HEALTH_CARVED` is set without `MOVEMENT_CARVED`.
- **2 new oracle tests (4b.0)**:
  - `healthSystem_lavaDamage_oneTick`: entity in lava loses 4 HP per tick; entity with 3 HP goes to -1 (destroyed in applyToMC).
  - `healthSystem_lavaDamage_priorityOverFireDamage`: entity in lava with FireTicks=40 (%20 tick) gets 4 HP lava damage (not 1 HP fire damage).
- `healthSystem_hashFlatAcrossCoreCounts` updated to include lava-damage entities in the determinism harness.
- `healthSystem_fireDamage_oneTick` assertion corrected: entity 4 (FluidStatus.LAVA, FireTicks=40) now correctly asserts health=1 (lava damage 4 HP, was incorrectly asserting no-damage).

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/ecs/HealthSystem.java` (lava-priority restructure)
- `src/test/java/io/github/mainulf/lattice/ecs/HealthSystemTest.java` (2 new tests, harness update, corrected assertion)
- `patches/server/0012-feat-2.7-LavaDamageSystem-carve-guard-ItemEntity-lav.patch` (new)

**replayDiff note:** The §2.7 gate is vacuous (oracle scenario has no lava — items spawn on ice/grass). The discriminating oracle is the unit test. To make it load-bearing, add a lava pool to the MinecraftServer oracle scenario (items 0–1 spawned in lava at `groundY`, would be destroyed by tick 2 in both vanilla and carved runs). This is the next step.

---

**Previously completed (session 40):**

### §3.1 multi-region replayDiff gate
- `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` → PASS 30/30.

### §2.6 ItemEntity health carve
- `ItemHealth(int value)` component; `HealthSystem` Phase.INPUT priority 0.
- Fire damage: 1 HP when `FireTicks > 0 && FireTicks % 20 == 0 && FluidStatus != LAVA`.
- `HEALTH_CARVED` flag; `seedHealthOnce()`; `applyToMC` health/discard.
- Patch 0011: guards `hurtServer(onFire(), 1.0F)` for ItemEntity under `!HEALTH_CARVED`.
- `ChunkedView` pre-filter invariant: all declared reads must be present on all entities. Resolved by seeding `FluidStatus(NONE)` on first sync when `HEALTH_CARVED`.

---

## Next step

**§2.7 discriminating oracle (lava scenario)** — make the replayDiff gate non-vacuous:
1. Modify `MinecraftServer.latticeInitScenario()` (patch 0007 area) to place a lava pool at some `(groundY, x=sx+0..1)` positions and spawn 2 items inside it (at groundY, in the lava block). These items will be destroyed by tick 2 in both vanilla and carved runs.
2. Run `./gradlew replayDiff` → PASS (with lava items destroyed in both paths).
3. Discriminator: comment out the lava-damage branch in HealthSystem → FAIL (items survive in carved but not vanilla).
4. Restore → PASS again.

**OR: §2.8 explosion/other damage sources** — `BombDamageSystem` or similar.

**OR: §3.2 cross-region message bus validation** — `KtLightingSystemTest.ktLightingSystem_crossRegionEquivalentToIntraRegion` already covers §1.6. This milestone may already be complete — just needs a HANDOFF notation.

**4b.0 applies:** write the discriminating oracle test first for any new carve.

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
- **HealthSystem lava-priority rule:** FluidStatus.LAVA → 4 HP lava damage (skips fire-damage check). This matches vanilla: `lavaHurt()` called when in lava; `baseTick` fire-damage check explicitly skips entities in lava.
- **ChunkedView pre-filter invariant:** all components declared in `ACCESS.reads()` must be present on ALL entities the system processes. Current resolution: seed `FluidStatus(NONE)` on all ItemEntities when `HEALTH_CARVED`.
- Fire damage guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity.
- Lava damage guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity (patch 0012 — belt-and-suspenders; actually unreachable in carved path since `applyEffectsFromBlocks()` is inside `!MOVEMENT_CARVED` block).
- Health sync in `applyToMC`: discard + `store.kill()` when health ≤ 0 (entity destroyed by fire or lava).
