# HANDOFF — session 37 (2026-06-06)

**State:** 122/122 tests green. `replayDiff` PASS 30/30 1-core and 4-core (no source changes to carved path this session).

**Completed this session:**

### §2.1 RegionBlockSnapshot.blockStateId + MC-bootstrap integration test
- `BlockSource`: added `default blockStateId(x,y,z)` returning 0 (air baseline)
- `RegionBlockSnapshot`: overrides `blockStateId` via `Block.getId(getBlockState(...))` — full state granularity, not just block type
- `RegionBlockSnapshotTest`: first MC-bootstrap integration test (4b.0 method)
  - Two states of OAK_LOG (axis variants) → distinct ids, proving full-state granularity
  - Uncaptured section → `Block.getId(AIR)`, confirming §2.1 air contract
  - `biomes=null` is safe: `getBlockState`/`setBlockState` never touch the biome palette; sections injected via reflection to avoid needing a real `Level` for `capture()`

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/ecs/BlockSource.java` (default blockStateId)
- `src/main/java/io/github/mainulf/lattice/RegionBlockSnapshot.java` (blockStateId override)
- `src/test/java/io/github/mainulf/lattice/RegionBlockSnapshotTest.java` (new — 2 MC-bootstrap oracle tests)

---

**Previously completed (session 36):**

**Completed this session:**

### §2.2 ItemEntity lifetime/despawn carve
- `Age` component — integer tick counter, ECS-owned
- `Despawn` component — marker staged by `LifetimeSystem` when `age >= 6000`
- `LifetimeSystem` — increments Age, respects INFINITE_LIFETIME (-32768), stages Despawn at limit; Phase.MOVEMENT priority 100
- `AGE_CARVED` flag (`-Dlattice.ageCarved`) in `LatticeServer`; constructor wires `LifetimeSystem` per region
- `LatticeServer.seedAgeOnce()` — seeds `Age` from MC entity once (first sync); subsequent ticks ECS owns it
- `applyToMC` — detects `Despawn` tag, calls `e.discard()`, calls `stores[ri].kill(id)` on main thread
- `ItemEntity.java` patch — added `setAge(int)` (getAge already existed), guards `age++` and `discard()` under `AGE_CARVED`
- `MinecraftServer.java` patch — scenario items 0–2 start at `age=5975`; they die at tick 25, making entity despawn detectable within the 30-tick `replayDiff` window. Sync guards updated to `MOVEMENT_CARVED || AGE_CARVED`
- `build.gradle.kts` — `latticeAgeCarve` property, `replayDiff` carved run gets `-PlatticeAgeCarve`

### Bug fix: `PhaseScheduler.precomputeMatchingEntities`
- Was filtering by `reads ∪ writes` — broke any system that *creates* a write-only component type (entities wouldn't have that type yet, so the parallel pre-filter returned 0 entities while serial path worked correctly)
- Fixed: filter by reads only. Write declarations are for conflict detection, not entity pre-filtering
- `ChunkedView` docstring updated to match

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/ecs/Age.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/Despawn.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/LifetimeSystem.java` (new)
- `src/main/java/io/github/mainulf/lattice/ecs/PhaseScheduler.java` (precomputeMatchingEntities fix)
- `src/main/java/io/github/mainulf/lattice/ecs/ChunkedView.java` (docstring)
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` (AGE_CARVED, seedAgeOnce, applyToMC despawn)
- `src/test/java/io/github/mainulf/lattice/ecs/LifetimeSystemTest.java` (new — 3 oracle tests)
- `patches/server/0008-2.2-LifetimeSystem-carve-ItemEntity-age-despawn-repl.patch`

---

## Next step

**§2.3 extend carved tick surface — PickupDelay or fluid movement.**

1. **`PickupDelay` carve** — simple countdown, new `PickupDelay` component, `PickupDelaySystem`. Seed from `ItemEntity.pickupDelay` in `syncFromMC`. Oracle test: 1-tick decrement assert + DeterminismHarness flat hash.

2. **Fluid movement** — items in water/lava are currently frozen in the carved path (`!MOVEMENT_CARVED` gates fluid physics). Carving needs a `FluidSource` interface (MC-free), extending the `BlockSource` contract. Add a water block to the replayDiff scenario.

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
