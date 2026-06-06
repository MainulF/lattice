# HANDOFF — session 39 (2026-06-06)

**State:** 134/134 tests green. `replayDiff` PASS 30/30 (single-region baseline confirmed; multi-region gate pending — see next step).

**Completed this session:**

### §2.5 FireTicks carve
- `FireTicks(int value)` component; `<= 0` = not on fire / extinguished sentinel
- `FireSystem` — Phase.AI priority 1 (after PickupDelaySystem at 0); decrements if > 0; floor at 0 (no underflow); negative values left unchanged
- `FIRE_CARVED` flag in `LatticeServer`; `seedFireTicksOnce()` reads `e.getRemainingFireTicks()` on first sync; `applyToMC` writes `setRemainingFireTicks(ft.value())`
- `Entity.java` patch (0010): guards `setRemainingFireTicks(remainingFireTicks - 1)` for `ItemEntity` under `!FIRE_CARVED`; fire damage (`hurtServer` every 20 ticks) is NOT guarded — vanilla still applies fire damage correctly since it reads ECS-written tick count from `applyToMC`
- `build.gradle.kts`: `latticeFireCarve` property for `runServer`; `-PlatticeFireCarve` added to `replayDiff` carved run
- `FireSystemTest`: 3 oracle tests (decrement, floor/zero-stop, DeterminismHarness hash-flat)

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/ecs/FireTicks.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/FireSystem.java` (new)
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (FIRE_CARVED, seedFireTicksOnce, applyToMC fire sync)
- `src/test/java/io/github/mainulf/lattice/ecs/FireSystemTest.java` (new)
- `patches/server/0010-feat-2.5-FireSystem-carve-guard-ItemEntity-fire-tick.patch` (new)
- `build.gradle.kts` (latticeFireCarve flag)

---

**Previously completed (session 38):**

### §2.3 PickupDelay carve
- `PickupDelay(int value)` component; `INFINITE = 32767`
- `PickupDelaySystem` — Phase.AI priority 0; skips value=0 and INFINITE; decrements by 1 each tick
- `PICKUP_CARVED` flag; `seedPickupDelayOnce()`; `applyToMC` writes back via `setPickUpDelay()`
- `ItemEntity.java` patch: guards `pickupDelay--` under `!PICKUP_CARVED`; adds `getPickupDelay()` accessor

### §2.4 Fluid movement carve
- `FluidStatus(int kind)` component: NONE/WATER/LAVA
- `syncFluidStatus()` synced per-tick (entities move in/out of water)
- `LiveMovementSystem` fluid branch: water (xz *= 0.99, buoyancy), lava (xz *= 0.95, same boost)
- `FluidMovementTest`: 6 discriminating oracle tests

---

## Next step

**§3.1 multi-region replayDiff gate** — the infrastructure is fully in place (Milestone S). Just needs verification:

```bash
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4
```

This runs the vanilla vs carved oracle with 4 ECS regions (entityId % 4 sharding) and 4 scheduler cores. Must PASS (all 30 tick hashes identical). If it fails, the cause will be in the ECS-to-MC sync path — check `syncFromMC`/`applyToMC` for cross-region routing issues.

**After §3.1 passes:**
- §2.6 ItemEntity health carve (fire damage decrement; involves patching `hurtServer` in ItemEntity)
- OR §3.2 cross-region message bus (region-local systems send messages to other regions via `commit.message()`)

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
- `seedFireTicksOnce()`: FireTicks seeded from MC ONCE. After first tick, FireSystem owns countdown.
- Fire damage (`hurtServer` every 20 ticks) is NOT guarded in Entity.java — vanilla applies damage using the ECS-synced tick count from `applyToMC`.
