# HANDOFF — session 40 (2026-06-06)

**State:** 137/137 tests green. `replayDiff` PASS 30/30 (1-core and 4-region/4-schedCores confirmed).

**Completed this session:**

### §3.1 multi-region replayDiff gate
- Ran `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` → PASS 30/30.
- Milestone S confirmed: the multi-region carved path is bit-identical to vanilla at N-core.

### §2.6 ItemEntity health carve
- `ItemHealth(int value)` component; value ≤ 0 = destroyed
- `HealthSystem` — Phase.INPUT (priority 0); reads pre-tick `FireTicks` snapshot (same value vanilla checks at `% 20 == 0`); applies 1 HP fire damage when `FireTicks > 0 && FireTicks % 20 == 0 && FluidStatus != LAVA`
- **Phase.INPUT chosen to avoid intra-phase conflict with FireSystem (Phase.AI):** both need `FireTicks` but in different roles (read vs read+write). §3.4 rule: unresolved conflicts = build error; assigning to separate phases resolves cleanly.
- **FluidStatus pre-filter invariant:** HealthSystem declares `FluidStatus` as a read (needed for `view.get`). `ChunkedView` (multi-core) pre-filters by ALL declared reads — so all entities must carry `FluidStatus` or they're excluded. `seedHealthOnce()` seeds `FluidStatus(NONE)` on first sync if absent; `syncFluidStatus()` updates it per-tick thereafter.
- `HEALTH_CARVED` flag in `LatticeServer`; `seedHealthOnce()` via `ITEM_HEALTH_FIELD` reflection (private field); `syncFromMC` condition now `MOVEMENT_CARVED || PICKUP_CARVED || HEALTH_CARVED` (extends syncFluidStatus to health-carved path)
- `applyToMC`: writes health back via reflection; if `health ≤ 0` → `item.onDestroyed(item); item.discard(); store.kill(id)` 
- Entity.java patch (0011): guards `hurtServer(serverLevel, damageSources().onFire(), 1.0F)` under `!HEALTH_CARVED` for `ItemEntity`
- `build.gradle.kts`: `latticeHealthCarve` property for `runServer`; `-PlatticeHealthCarve` added to `replayDiff` carved run
- `HealthSystemTest`: 3 oracle tests (fire decrement, two-event 40→20 sequence, DeterminismHarness hash-flat)

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/ecs/ItemHealth.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/HealthSystem.java` (new)
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (HEALTH_CARVED, seedHealthOnce, ITEM_HEALTH_FIELD, applyToMC health/discard, syncFromMC condition)
- `src/test/java/io/github/mainulf/lattice/ecs/HealthSystemTest.java` (new)
- `patches/server/0011-feat-2.6-HealthSystem-carve-guard-ItemEntity-fire-da.patch` (new)
- `build.gradle.kts` (healthCarve flag)

---

**Previously completed (session 39):**

### §2.5 FireTicks carve
- `FireTicks(int value)` component; `FireSystem` — Phase.AI priority 1
- `FIRE_CARVED` flag; `seedFireTicksOnce()`; `applyToMC` fire sync
- Entity.java patch (0010): guards `setRemainingFireTicks(remainingFireTicks - 1)` for ItemEntity under `!FIRE_CARVED`

---

## Next step

**§2.7 lava damage carve** — the natural continuation of §2.6. Currently lava damage (`hurtServer(serverLevel, damageSources().lava(), 4.0F)`) is NOT guarded for ItemEntities. Scope:
1. Guard the lava-damage `hurtServer` call in Entity.java's lava interaction code (line ~614 of Entity.java)
2. Add a `lavaHurt()` path in `HealthSystem` or a new `LavaDamageSystem`: when `FluidStatus.LAVA` && lava-damage condition → subtract 4 HP
3. Oracle test first (4b.0)

**OR: §3.2 cross-region message bus validation** — the infrastructure already exists and `KtLightingSystemTest.ktLightingSystem_crossRegionEquivalentToIntraRegion` already covers §1.6. This milestone may already be complete — just needs a HANDOFF notation.

**4b.0 applies:** write the discriminating oracle test first for any new carve.

---

## Critical invariants (do not break)

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays MC-free (`ecs/` package). Never put `BlockState` through `View`.
- `blockStateId` is opaque: callers compare IDs, never interpret numerics.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `seedAgeOnce()`: Age is seeded from MC ONCE per entity lifetime.
- `PhaseScheduler.precomputeMatchingEntities`: filter by reads only (not writes). Write-only components may not exist on entities yet.
- `FluidStatus` synced per-tick (not seeded-once): entities move in/out of fluid each tick.
- FRICTION_AIR = 0.98F (float) for vx/vz; FRICTION_Y = 0.98 (double) for vy — distinct precision paths.
- `seedFireTicksOnce()`: FireTicks seeded from MC ONCE. After first tick, FireSystem owns countdown.
- `seedHealthOnce()`: ItemHealth seeded from MC ONCE. After first tick, HealthSystem owns it.
- `HealthSystem` in Phase.INPUT, `FireSystem` in Phase.AI — separate phases required (§3.4: no intra-phase conflict on FireTicks).
- **ChunkedView pre-filter invariant:** all components declared in `ACCESS.reads()` must be present on ALL entities the system is expected to process. If a component is optionally read, either: (a) ensure all entities carry it via syncFromMC/seedOnce, or (b) do NOT declare it as a read (but then `view.get()` will throw `IllegalAccessError` in ChunkedView). Current resolution: seed FluidStatus(NONE) on all ItemEntities when HEALTH_CARVED.
- Fire damage (`hurtServer` every 20 ticks) is guarded in Entity.java under `!HEALTH_CARVED` for ItemEntity.
- Health sync in `applyToMC`: discard + `store.kill()` when health ≤ 0 (entity destroyed by fire).
