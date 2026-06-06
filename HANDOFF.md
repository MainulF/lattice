# HANDOFF — session 38 (2026-06-06)

**State:** 131/131 tests green. `replayDiff` PASS 30/30.

**Completed this session:**

### §2.3 PickupDelay carve
- `PickupDelay(int value)` component; `INFINITE = 32767`
- `PickupDelaySystem` — Phase.AI priority 0; skips value=0 and INFINITE; decrements by 1 each tick
- `PICKUP_CARVED` flag in `LatticeServer`; `seedPickupDelayOnce()` reads private `pickupDelay` field via cached reflection `Field`
- `applyToMC`: writes back `pd.value()` via `item.setPickUpDelay()` when PICKUP_CARVED
- `ItemEntity.java` patch: guards `pickupDelay--` under `!PICKUP_CARVED`; adds `getPickupDelay()` public accessor
- `build.gradle.kts`: `latticePickupCarve` property; carved replayDiff run gets `-PlatticePickupCarve`
- `PickupDelaySystemTest`: 3 oracle tests (decrement, zero stop, DeterminismHarness flat hash)

### §2.4 Fluid movement carve
- `FluidStatus(int kind)` component: NONE/WATER/LAVA
- `LatticeServer.syncFluidStatus()` — synced per-tick (entities move in/out of water); uses `isInWater() && getFluidHeight(WATER) > 0.1` threshold matching vanilla guard
- `LiveMovementSystem` fluid branch: water (xz *= 0.99, buoyancy if vy < 0.06), lava (xz *= 0.95, same boost); vy uses FRICTION_Y (double 0.98), vx/vz use FRICTION_AIR (float 0.98F)
- `FluidStatus.class` added to ACCESS reads (SnapshotView enforcement + entity pre-filter)
- `FluidMovementTest`: 6 discriminating oracle tests (water/lava formula, buoyancy threshold, NONE + absent fallback to gravity, DeterminismHarness hash-flat)
- `LiveMovementSystemTest`: all spawns include FluidStatus(NONE) (ACCESS reads enforcement)

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/ecs/FluidStatus.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/LiveMovementSystem.java` (fluid branch)
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (PICKUP_CARVED, syncFluidStatus, applyToMC pickup)
- `src/test/java/io/github/mainulf/lattice/ecs/FluidMovementTest.java` (new)
- `src/test/java/io/github/mainulf/lattice/ecs/LiveMovementSystemTest.java` (FluidStatus(NONE) spawns)
- `patches/server/0009-feat-2.3-PickupDelaySystem-carve-guard-pickupDelay-a.patch` (new)

---

**Previously completed (session 37):**

### §2.1 RegionBlockSnapshot.blockStateId + MC-bootstrap integration test
- `BlockSource`: added `default blockStateId(x,y,z)` returning 0 (air baseline)
- `RegionBlockSnapshot`: overrides `blockStateId` via `Block.getId(getBlockState(...))` — full state granularity
- `RegionBlockSnapshotTest`: first MC-bootstrap integration test (4b.0 method)

### §2.2 ItemEntity lifetime/despawn carve
- `Age`, `Despawn` components; `LifetimeSystem` Phase.MOVEMENT priority 100
- `AGE_CARVED` flag; `seedAgeOnce()`; `applyToMC` calls `discard()`
- `PhaseScheduler.precomputeMatchingEntities` bug fix: filter by reads only (not writes)

---

## Next step

**§2.5 on-fire / arrow-in-block carve** — or **§3.1 region-split gate**.

Option A — §2.5 extend carved surface further:
- `FireStatus` component — ticks remaining on fire; guard `ItemEntity.setSecondsOnFire()` and the fire-tick countdown under `!CARVED`
- ECS takes ownership: `FireSystem` decrements each tick; `applyToMC` syncs back

Option B — §3.1 region split:
- Wire `RegionCoordinator` with N regions; `regionFor(entityId)` splits by entityId % N
- Gate: `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` must PASS

**4b.0 applies:** write the discriminating oracle test first.

---

## Critical invariants (do not break)

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays MC-free (`ecs/` package). Never put `BlockState` through `View`.
- `blockStateId` is opaque: callers compare IDs, never interpret numerics. Stable on a fixed binary.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `seedAgeOnce()`: Age is seeded from MC ONCE per entity lifetime. Never overwrite after first sync.
- `PhaseScheduler.precomputeMatchingEntities`: filter by reads only (not writes). Write-only components may not exist on entities yet.
- `FluidStatus` synced per-tick (not seeded-once): entities move in/out of water each tick.
- FRICTION_AIR = 0.98F (float) for vx/vz; FRICTION_Y = 0.98 (double) for vy — distinct precision paths.
