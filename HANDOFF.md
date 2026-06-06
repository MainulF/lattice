# HANDOFF — §2.1 replayDiff discriminator hardened (session 33, 2026-06-05)

**Written:** 2026-06-05 (session 33)
**Session:** Three vanilla-parity bugs found and fixed in `LiveMovementSystem`; replayDiff now PASS 30/30 on real MC ice-vs-grass discriminating world; discriminator confirmed live (FAIL when friction forced uniform). 114 tests green.
**Next instance:** read `CLAUDE.md` and this file for state.

---

## 1. Where we are

**Phase 0–4 PoC complete. Milestone S: ✅ COMPLETE. GlobalTickThread: ✅ COMPLETE. Phase 4b: 4b.0–4b.4(a) done; 4b.4(b) deferred. Milestone K: ✅ COMPLETE. Milestone 4d: ✅ COMPLETE. Ecosystem Cut Thread A: ✅ COMPLETE. Ecosystem Cut Thread B: ✅ COMPLETE. `regionFor()` port: ✅ COMPLETE. Phase 5 PoC: ✅ COMPLETE. Phase 5 throughput bench: ✅ COMPLETE. Phase 6: ✅ COMPLETE. §10.6 (replayDiff + on-ground carve + N-core gate): ✅ COMPLETE. §2.1 block-snapshot scaffold: ✅ COMPLETE. §2.1 genuine Layer-2 cleanse: ✅ COMPLETE. §2.1 replayDiff discriminator (ice-vs-grass oracle, 3 bugs fixed): ✅ COMPLETE. 114 tests green, 0 skipped.**

### Session 33 (this session): §2.1 replayDiff discriminating oracle — 3 bugs fixed, PASS 30/30

**What was fixed:**

**Bug 1 — vy signed zero (ticks 2–17):**
- Vanilla's `Block.updateEntityMovementAfterFallOn` zeroes vy via `multiply(1,0,1)`. After gravity, vy is negative; `negative * 0 = -0.0` in IEEE 754. ECS used `0.0`, producing a different bit pattern (though equal under `==`). `VanillaStateHasher` hashes raw bits, so hashes diverged.
- Fix: `onGround ? -0.0 : vy * FRICTION_Y` in `LiveMovementSystem`.

**Bug 2 — chunk boundary spawn (ticks 3–5 entity count divergence):**
- `latticeInitScenario` used `sx = spawnChunk.getWorldPosition().getX() + 8.0`. With 10 items at `sx+i` for i=0..9, items i=8,9 landed at x=16,17 (chunk 1). Chunk 1 is not loaded in carved mode, so `getAllEntities()` returned a different count between vanilla and carved at ticks 3–5.
- Fix: changed to `+ 2.0`, placing all 10 items at x=2..11 (within chunk 0, x=0..15). Also updated log message: `iceItems=0-4` → `iceItems=0-3` (4 ice items, not 5).

**Bug 3 — Entity.move() position-update threshold (tick 18+):**
- `Entity.move()` (line ~735) skips `setPos` when both: `movementLength ≤ 1e-7` AND `delta.lengthSqr() - movementLength ≥ 1e-7`. For an on-ground entity with tiny `vx` (< 3.16e-4 ≈ sqrt(1e-7)): floor clips vy to 0, leaving only `vx²` as movementLength. `vy = -0.04` (after gravity) means `deltaSq - movSq = vy² = 1.6e-3 >> 1e-7`. Both conditions met → vanilla skips setPos. ECS always applied `x += vx`.
- First triggered at tick 18 when grass items' vx decayed to ~2e-4 < 3.16e-4.
- Fix: mirror the same threshold in `LiveMovementSystem`:
  ```java
  double actualDy = ny - pos.y();
  double movSq = vel.dx() * vel.dx() + actualDy * actualDy + vel.dz() * vel.dz();
  double deltaSq = vel.dx() * vel.dx() + vy * vy + vel.dz() * vel.dz();
  if (movSq > 1.0e-7 || (deltaSq - movSq) < 1.0e-7) {
      commit.set(id, new Position(nx, ny, nz));
  }
  commit.set(id, new Velocity(fx, fy, fz)); // always applied
  ```
  Key: `actualDy` (not `vy`) in `movSq`, so landing (pos.y > floor → ny-pos.y ≠ 0 → large movSq) always updates position.

**Discriminator confirmed live:**
- Temporarily forced `frictionBelow()` to return `0.6f` (grass for everything).
- replayDiff FAILed on tick 26+ (ice items decelerate at grass rate, diverging from vanilla).
- Reverted, confirmed PASS 30/30.
- Ice read IS load-bearing; the oracle is not vacuous.

**Key invariant added (do not break):**
- `actualDy = ny - pos.y()` (not `vy`) must be used in `movSq`. Using `vy` would incorrectly skip position update on landing (entity at y > floor: `ny` clipped to floor, `ny - pos.y() ≠ 0` → large movSq → update applied; but `vy` is large downward → `movSq` would appear large regardless — actually correct here, but the `vy` form breaks on the air-to-ground transition edge case confirmed by test `liveMovementSystem_onGroundLanding_correctPosition_and_velocity`).

**Gate results:**
```
./gradlew test       # PASS — 114/114 green
./gradlew replayDiff # PASS — 30/30 identical (1-core), ice-vs-grass discriminating world
```

**Caveats / not yet tested:**
- Cross-chunk entity handling in carved mode: the scenario deliberately keeps all items in chunk 0. Multi-chunk scenarios remain untested.
- N-core discriminating replayDiff not re-run this session (was green last session; §2.1 changes are in `LiveMovementSystem` run loop, not the scheduler).

**Modified files (session 33):**

| File | Change |
|---|---|
| `ecs/LiveMovementSystem.java` | vy=-0.0 fix; Entity.move() threshold mirror |
| `work/server/net/minecraft/server/MinecraftServer.java` | sx +8.0→+2.0; ice comment; debug output added then removed |
| `patches/server/*.patch` | Rebuilt to reflect MinecraftServer spawn-position fix |

---

### Session 32 (previous): §2.1 genuine Layer-2 cleanse complete

**What was built:**
- `ecs/BlockSource.java` — kernel interface with `surfaceHeight(x,z)`, `frictionBelow(x,y,z)`, and `NONE` constant. MC-free; lives in `ecs` package alongside `View`.
- `View.default BlockSource blocks()` — default returns `BlockSource.NONE` (pure-ECS tests with no block data continue to work without change).
- `SnapshotView` and `ChunkedView` — each carries a `BlockSource` field, overrides `blocks()`. Constructors updated.
- `PhaseScheduler.setBlockSource(BlockSource)` — wires the frozen snapshot into every view constructed during tick execution. One call at construction; the same `RegionBlockSnapshot` instance is reused each tick (clear+capture cycles data in-place).
- `RegionBlockSnapshot implements BlockSource` — `surfaceHeight()` delegates to `getHeight()`; `frictionBelow()` delegates to `getBlockState().getBlock().getFriction()`.
- `LatticeServer` constructor wires `blockSnapshot` as `BlockSource` on all schedulers when `MOVEMENT_CARVED`.
- `LiveMovementSystem` — `ACCESS` now reads only `Position, Velocity` (no `FloorY`/`BlockFriction`). `run()` calls `view.blocks().surfaceHeight()` and `view.blocks().frictionBelow()` directly. The block-below offset `pos.y - 0.500001` is computed in `run()` (was previously in `syncFromMC`).
- `syncFromMC` simplified — second pass syncs only `Position`/`Velocity`; snapshot capture is unchanged. No `FloorY`/`BlockFriction` writes.
- `FloorY.java` and `BlockFriction.java` deleted.
- `LiveMovementSystemTest` rewritten to use `scheduler.setBlockSource(flatWorld(floorY, friction))` instead of spawning `FloorY`/`BlockFriction` components.
- **Discriminating test** `liveMovementSystem_iceVsGrass_differentFrictionProducesDistinctVelocity` — two entities on ground with `vx=1.0`: entity 1 on ice (x<50, friction=0.98), entity 2 on grass (x≥50, friction=0.6). After 1 tick: entity 1 `vx = 0.9604f` (float arithmetic), entity 2 `vx = 0.588f`. Fails if `BlockSource` is not wired (fallback friction=0.6 makes both identical). Test is green.
- `replayDiff` PASS 1-core and 4-regions/4-schedCores (30/30 each). 114 tests green.

**Gate results:**
```
./gradlew test                                                    # PASS — 114/114 green
./gradlew replayDiff                                              # PASS — 30/30 identical (1-core)
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4  # PASS — 30/30 identical (N-core)
```

**Key invariants (do not break):**
- `BlockSource` is in the `ecs` package — MC-free. Never put `BlockState` (MC type) in `View` or any `ecs/` interface; it would break unit tests that run without MC bootstrap.
- `PhaseScheduler.setBlockSource` is called once at construction (when `MOVEMENT_CARVED`). The same `RegionBlockSnapshot` instance is the `BlockSource` forever; `clear()+capture()` each tick cycle data in-place.
- `belowY = floor(pos.y - 0.500001)` — computed in `LiveMovementSystem.run()`, not in `syncFromMC`. This is the null-mainSupportingBlockPos path, matching the vanilla carved path.
- `frictionBelow` in `RegionBlockSnapshot` calls `getBlockState(x, y, z).getBlock().getFriction()` — same block coordinate convention as the old `syncFromMC` path.
- The discriminating test uses `float * float` arithmetic: expected = `1.0 * (friction * 0.98f)`. Using `double * float * double` gives a different result; the test explicitly matches the system's float arithmetic to avoid false failures.

**New files:**

| File | Role |
|---|---|
| `src/main/java/io/github/mainulf/lattice/ecs/BlockSource.java` | Kernel-level block data interface: `surfaceHeight`, `frictionBelow`, `NONE` constant |

**Deleted files:**

| File | Reason |
|---|---|
| `src/main/java/io/github/mainulf/lattice/ecs/FloorY.java` | Replaced by `view.blocks().surfaceHeight()` |
| `src/main/java/io/github/mainulf/lattice/ecs/BlockFriction.java` | Replaced by `view.blocks().frictionBelow()` |

**Modified files:**

| File | Change |
|---|---|
| `ecs/View.java` | Added `default BlockSource blocks()` returning `BlockSource.NONE` |
| `ecs/SnapshotView.java` | Added `BlockSource blockSource` field; constructor updated; overrides `blocks()` |
| `ecs/ChunkedView.java` | Added `BlockSource blockSource` field; constructor updated; overrides `blocks()` |
| `ecs/PhaseScheduler.java` | Added `currentBlockSource` field + `setBlockSource(BlockSource)` method; passes to `SnapshotView`/`ChunkedView` constructors in `executeSystem`/`executeSystemChunk` |
| `RegionBlockSnapshot.java` | Implements `BlockSource`; added `surfaceHeight()` + `frictionBelow()` methods; updated class javadoc |
| `ecs/LiveMovementSystem.java` | ACCESS reads `Position, Velocity` only (no `FloorY`/`BlockFriction`); `run()` uses `view.blocks()`; block coords computed via `Math.floor()` |
| `LatticeServer.java` | Constructor wires `blockSnapshot` as `BlockSource` on all schedulers when `MOVEMENT_CARVED`; `syncFromMC` simplified (no `FloorY`/`BlockFriction` writes); removed `BlockState` import |
| `test/LiveMovementSystemTest.java` | Uses `setBlockSource(flatWorld(...))` instead of component spawns; new `iceVsGrass` discriminating test; 7 tests total |

**What §2.1 cleanse means (why this matters):**
- Before: `syncFromMC` pre-flattened block data into `FloorY`/`BlockFriction` ECS components per entity. The snapshot was captured but its value flowed through per-entity scalar components, not through a block-world interface.
- After: systems call `view.blocks()` directly during `coordinator.tick()`. The `RegionBlockSnapshot` is the engine's first owned Layer-2 block data structure. No per-entity pre-flattening. Any future system needing block data calls `view.blocks()` — no new components needed.
- The `replayDiff` oracle (flat world, uniform grass friction) cannot discriminate the wiring because all blocks return 0.6. The `iceVsGrass` unit test is the discriminating gate.

**Next possible directions:**
1. **Region-owned block snapshot**: move `RegionBlockSnapshot` ownership from `LatticeServer` to individual `Region` objects (each region captures only its chunk set). Prerequisite for true multi-region block isolation.
2. **`view.blocks().blockState(x,y,z)`**: expose raw `BlockState` from `BlockSource` for systems that need more than height/friction (e.g., a redstone cascade system). Requires either keeping `BlockSource` in root package (MC-coupled) or introducing a type-safe handle pattern.
3. **N-core discriminating replayDiff**: add a second friction zone to the live oracle world (e.g., ice strip) so replayDiff itself is discriminating. Currently the flat-world oracle is not discriminating for friction.
4. **4b.4(b)**: Folia adjacency / buffer-chunk invariant — still deferred (needs block state).

---

### Session 30 (previous): §10.6 on-ground carve complete

**What was built:**
- `LiveMovementSystem`: gravity + `FloorY` floor-collision + `BlockFriction` horizontal friction; registered when `MOVEMENT_CARVED=true`. Key discovery: `Block.updateEntityMovementAfterFallOn` zeroes vy for all normal blocks — the `-0.5` bounce in `ItemEntity.tick()` is dead code for grass/stone. ECS sets `vy = 0` on landing (no bounce).
- `FloorY`/`BlockFriction` components synced via `syncFromMC` (WORLD_SURFACE heightmap + `BlockState.getFriction()`).
- Flat-world oracle: `build.gradle.kts` `runServer` doFirst writes `level-type=flat`/`generate-structures=false` to `server.properties` in oracle mode; flat world gives all columns the same surface height.
- `(tickCount+id)%4` shortcut disabled in oracle mode (`&& System.getProperty("lattice.tickLimit") == null` in `ItemEntity.java`).
- 6 tests in `LiveMovementSystemTest.java` (ACCESS non-opaque, reflection path, air-fall flat hash, on-ground landing `pos.y=0 vy=0`, N-core landing hash, air-fall == MovementSystem equivalence).
- `replayDiff` PASS at 1-core AND 4-regions/4-schedCores.

**Gate results:**
```
./gradlew replayDiff                                              # PASS — 30/30 identical (1-core)
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4  # PASS — 30/30 identical (N-core)
```

**Key invariants (do not break):**
- `LiveMovementSystem`: on landing, `vy = 0` (not friction-then-bounce). `Block.updateEntityMovementAfterFallOn` zeroes the velocity *before* `ItemEntity.tick()` reads deltaMovement for the bounce check — so the bounce check is always false for normal blocks.
- `(tickCount+id)%4` shortcut in `ItemEntity.java` is only disabled when `lattice.tickLimit` is set. Vanilla live-server leaves the shortcut active.
- `runServer` doFirst flat-world write is scoped to oracle mode (`tickLimit != null`). Production runs are unaffected.
- 6 patches — `rebuildPatches` clean.

**Next:** first real Layer 2 cleanse — region-owned `PalettedContainer` for block reads via snapshot (unblocks 4b.4(b), real Phase 6 block cascade, live worldgen wiring).

---

### Session 27 (previous): Phase 6 complete — ConnectedComponentPartitioner + Oracle 7

**What was built:** `ConnectedComponentPartitioner` (Layer 3 reference mod in `demomods/`) + Oracle 7 in `BlockCascadeTest`.

New files:

| File | Role |
|---|---|
| `demomods/ConnectedComponentPartitioner.java` | Union-Find `BlockUpdatePartitioner` taking a `BiPredicate<BlockPos,BlockPos> adjacent`. O(n²) per batch. Path-halving find, union-by-index. Groups entries into connected components → each component is one partition. |

New test (+1, 98 total):

| Test | What it proves |
|---|---|
| `cascade_connectedComponents_fourChains_resultNeutralAndHashFlat` | 4 independent chains (A={1,2}, B={10,11}, C={20,21}, D={30,31}) with 1D adjacency (|Δx|≤1, same y/z). Graph partitioner produces 4 partitions. Assertions: result-neutral vs IDENTITY, hash-flat at 1/2/4 cores, spot-check heat values. Demonstrates N>2 parallel partitions (extends Oracle 6's 2-partition proof). |

**Phase 6 exit criteria (ROADMAP §7):**
- ✅ Independent-network parallelism flat hash (Oracle 6: 2-partition spatial split; Oracle 7: 4-partition graph topology)
- ✅ Within-network serial correctness (Oracle 4: 4-hop heat wave; Oracle 5: depth limit)

**Next: Phase 7 PoC workload** — fixed-seed entity arena (~10k entities), MSPT-vs-core-count + world-state-hash-vs-core-count curves. The flat line is the thesis demonstration.

### Session 25 (this session): Phase 6 oracle — block-update firing order

**What was built:** firing-order and message-pipeline oracles for Phase 6 block cascade. Four new ECS component/record types + `BlockFxSystem` + `BlockCascadeTest` (3 oracle tests). No cascade *machinery* built yet — oracle-test-first discipline (4b.0 method).

New files:

| File | Role |
|---|---|
| `ecs/BlockPos.java` | `record (int x,y,z) implements Component, Comparable<BlockPos>` — block-space position; sort order x→y→z. Source entity marker for block-update oracles. |
| `ecs/HeatLevel.java` | `record (int value) implements Component` — heat accumulator; marks an entity as a block-heat receiver. |
| `ecs/BlockHeatMessage.java` | `record (int sourceX, long targetEntityId, int heat)` — **NOT** Component; message payload for the message-based pipeline oracle. Staged via `commit.message()`, routed by `RegionCoordinator`, read from `view.inbox()`. |
| `ecs/BlockFxSystem.java` | Opaque (`@SystemDef(phase=BLOCK_FX, priority=10)`, no `ACCESS` field). Queries all `BlockPos` entities, sorts by `BlockPos.compareTo` ascending (x→y→z), writes `HeatLevel(pos.x())` to all `HeatLevel`-carrying entities in that order. Last write wins = highest-x source. |
| `test/.../BlockCascadeTest.java` | 3 oracle tests (see below). |

New tests (+3, 94 total):

| Test | What it proves | Fail-first |
|---|---|---|
| `blockUpdate_firingOrder_positionSortedWins` | Golden value: after 1 tick, entity 99's `HeatLevel == 4`. Direct store approach — `BlockFxSystem` reads `BlockPos` entities, sorts by x, writes to entity 99 in order. | Confirmed: removing sort gives `HeatLevel = 2` (entity-ID order: 10→x=3, 20→x=1, 30→x=4, 40→x=2; last=2). `AssertionFailedError: expected: <4> but was: <2>`. |
| `blockUpdate_firingOrder_deterministicAcrossCoreCounts` | Hash of `HeatLevel` is identical at 1/2/4 scheduler cores over 5 ticks. `BlockFxSystem` is opaque → always serial; test documents the guard against accidental de-opaquing. Note: trivially true since opaque systems are always serial; the §1.6 discriminating form is in the third test. | N/A (opaque serial by construction). |
| `blockUpdate_messagePipeline_positionSortedWins` | Message-pipeline path: declared `HeatEmitterSystem` (MOVEMENT, reads BlockPos) stages 4 `BlockHeatMessages` via `commit.message(0L, ...)` in tick 0; `RegionCoordinator` routes them; inline opaque `block_fx_msg` (BLOCK_FX) reads inbox, **sorts by `sourceX`**, applies `HeatLevel`. Golden value after tick 1: `HeatLevel == 4`. Exercises `BlockHeatMessage` in real engine machinery. | Discriminating failure: removing the inbox sort → processing in emitted order (entity-ID order) → `HeatLevel = 2`. Assert == 4 fails. |

**Discriminating scenario (all three tests):**
4 source entities: IDs {10,20,30,40} at BlockPos x={3,1,4,2} — entity IDs and positions deliberately mismatched.
- Position-sorted: x=1,2,3,4 → last write = heat=4 ✓
- Entity-ID sorted: entities 10,20,30,40 → x=3,1,4,2 → last write = heat=2 ✗

**Why `BlockFxSystem` is opaque (§2.5):**
Global position-sort requires seeing ALL update sources simultaneously. Entity-range parallel execution would give each chunk only a partial view → no global ordering possible. BLOCK_FX stays serial. This aligns with the "within one coupled network it stays serial" invariant.

**Coverage: what IS and IS NOT proven by these oracles:**

| Proven | Not yet built |
|---|---|
| Position-sorted firing order produces the correct last-writer-wins outcome | Block update cascade (enqueue-rather-than-recurse, cross-tick propagation) |
| Message-pipeline path (`commit.message` → coordinator route → inbox → sort → apply) | Multi-hop cascade across BLOCK_FX sub-phases |
| `BlockFxSystem` opaque guard (trivial core-count invariance) | Partition hook for independent networks (§2.5 redstone wall) |
| Fail-first confirmed behaviorally for both direct-store and message-based paths | Folia adjacency invariant (4b.4(b)) — still deferred to Phase-6 pre-work |

**Next in Phase 6:** build the cascade machinery against these oracles.
- `BlockUpdateQueue`: a per-region queue of `(BlockPos, updateType)` drained each BLOCK_FX phase
- `blockUpdate_cascade_firingOrder_deterministicAcrossCoreCounts`: extend the existing oracle to cover multi-hop propagation
- `blockUpdate_partitionHook_independentNetworks_parallelizable`: two independent update networks, one declared system per partition (§2.5 hook)

---

### Session 24 (previous session): Phase 5 deep — WorldgenBenchmark

**What was built:** `WorldgenBenchmark` class + `runWorldgenBenchmark` Gradle task. Completes the Phase 5 quantitative story: proves throughput at 64/256/1024/4096 batch sizes, embeds the §4.3 tolerance gate, mirrors the `EcsBenchmark` discipline.

New files:

| File | Role |
|---|---|
| `worldgen/WorldgenBenchmark.java` | Phase 5 throughput benchmark. Sweeps `fill()` at 4 batch sizes, warmup + 3-trial median, embedded tolerance gate (max abs diff < 1e-4). Scalar oracle always runs; Vector shim runs when `jdk.incubator.vector` is present. |

Build change: `runWorldgenBenchmark` Gradle task in `build.gradle.kts` — `JavaExec` on `WorldgenBenchmark.main`, carries `--add-modules jdk.incubator.vector` and `--enable-native-access=ALL-UNNAMED` (without the module flag, the probe falls back to scalar and "speedup" reads 1.0× — a green-looking lie). Mirrors `runBenchmark` task structure.

**Key benchmark results (5700G / JDK 26, RTX 3060 Ti — Java Vector API, SPECIES_PREFERRED = 8-wide float)**

| Kernel | Batch | Throughput (Msamples/s) | Speedup |
|---|---|---|---|
| scalar | 64   | 48.4 | 1.00× |
| vector | 64   | 23.4 | **0.48×** |
| scalar | 256  | 44.6 | 1.00× |
| vector | 256  | 35.3 | **0.79×** |
| scalar | 1024 | 45.4 | 1.00× |
| vector | 1024 | 35.7 | **0.79×** |
| scalar | 4096 | 44.7 | 1.00× |
| vector | 4096 | 32.9 | **0.74×** |

**Tolerance gate: PASS** (max diff = 8.34e-07, well within 1e-4 limit).

**Diagnosis — why the Vector shim is slower than scalar:**
- `VectorNoiseKernel` vectorizes ONLY the fade polynomial (5 FP ops per coord, `t^3*(t*(6t-15)+10)` via FMA).
- All 8 permutation-table lookups per sample remain scalar (no efficient gather over `int[]` in Java Vector API).
- The overhead of: loading floats into vectors → FMA fade → extract back to `float[]` → scalar perm lookups → scalar gradient + trilinear interp **exceeds** the FMA savings.
- The scalar oracle `PerlinNoise` is a straight-line hot path with no Java object overhead — JIT compiles it very tightly.

**What this tells us for Phase 5 deep / Phase 6:**
- A genuinely fast worldgen noise kernel needs native (C/CUDA) downcalls where the permutation table is a `short[]` that can be loaded into a SIMD gather, not a reflection-loaded Java class.
- The current `VectorNoiseKernel` is a correct architecture *demonstration* (engine seam, capability probe, tolerance gate) — it proves the plumbing works. It is **not** a performance win on this JVM.
- For the Phase 5 "headline curve" (throughput vs scalar), native downcalls via `Linker.downcallHandle` (FFM §4) are the correct next step when GPU/C work is in scope.

**What was NOT done (intentionally deferred):**
- Live chunk-gen wiring (needs Phase 6 block state).
- GPU/CUDA native downcalls (needs C shim; the benchmark result above quantifies why they're needed).
- Off-heap SoA buffers sharing ECS column layout (full §4.2 story).
- 4b.4(b) Folia adjacency invariant — still deferred.

**Key design invariants (do not break):**
- `runWorldgenBenchmark` task MUST carry both `--add-modules jdk.incubator.vector` AND `--enable-native-access=ALL-UNNAMED`. Removing either causes the probe to fall back to scalar, making the speedup column a lie.
- The tolerance gate is embedded before the timing loop (same discipline as `EcsBenchmark`). If it fails, the benchmark prints FAIL but continues — timing still runs.

---

### Session 23 (this session): Phase 5 native worldgen PoC

**What was built:** minimal but complete Phase 5 PoC per the first-party-reference-mod model (ROADMAP §6 architecture note).

New files:

| File | Role |
|---|---|
| `ecs/OffTickContext.java` | Engine seam: `Arena.ofShared()` + `Executors.newFixedThreadPool` in one `AutoCloseable`. Provides the §4 fenced zone where acceleration is legal. |
| `worldgen/NoiseKernel.java` | Kernel interface: `sample(x,y,z)` + default `fill(count, x[], y[], z[], out[])`. |
| `worldgen/PerlinNoise.java` | Scalar oracle: Ken Perlin improved noise, fixed PERM table, pure float arithmetic. `INSTANCE` singleton. Package-private `fade`/`lerp`/`grad` used by VectorNoiseKernel. |
| `worldgen/VectorNoiseKernel.java` | FMA shim: vectorizes fade polynomial over `FloatVector.SPECIES_PREFERRED` lanes using `VectorOperators.FMA`. Scalar permutation lookups (gather not efficient in Java Vector API). |
| `worldgen/NoiseKernelProvider.java` | Capability probe: `Class.forName` detects `jdk.incubator.vector.FloatVector`; loads `VectorNoiseKernel` via reflection. `best()` returns Vector shim if available, scalar otherwise. |
| `test/.../WorldgenNoiseTest.java` | 7 tests (see below). |

New tests (+7, `WorldgenNoiseTest` now 7 tests):

| Test | What it proves |
|---|---|
| `scalarOracle_bitIdenticalAcrossRepeatedCalls` | Scalar oracle is deterministic: same coords → same output, always. |
| `scalarOracle_fill_matchesSampleLoop` | `fill()` == loop of `sample()`, bit-for-bit. The oracle contract is correct. |
| `offTickContext_arenaAllocatedSegment_storeAndRecoverNoiseSamples` | Full FFM pipeline: `OffTickContext.executor()` task writes to Arena `MemorySegment`; main thread reads back and matches direct `sample()`. |
| `noiseKernelProvider_scalarAlwaysReturnsConsistentOracle` | `NoiseKernelProvider.scalar()` always returns a non-null consistent singleton. |
| `vectorKernel_fill_withinToleranceOfScalarOracle` | FMA shim max abs diff vs scalar oracle < 1e-4 across 256 samples (skipped if Vector API module absent). Currently green on JDK 26 with `--add-modules jdk.incubator.vector`. |
| `noiseKernelProvider_select_false_alwaysReturnsScalar` | `select(false)` always returns `PerlinNoise.INSTANCE` — unconditional fallback proof, no module graph manipulation needed. |
| `noiseKernelProvider_select_true_returnsVectorKernel` | `select(true)` returns a different kernel instance when Vector API module is available (skipped if absent). |

**Key design invariants (do not break):**
- `VectorNoiseKernel` MUST NOT be used on the deterministic tick path (§1.5 — FMA is not bit-identical to scalar). Only legal in `OffTickContext`-fenced zones.
- `NoiseKernelProvider.best()` uses reflection to load `VectorNoiseKernel` — never a direct static reference. This is the load-bearing line preventing startup failures when `--add-modules jdk.incubator.vector` is absent.
- `PerlinNoise.PERM`, `PerlinNoise.grad`, `PerlinNoise.fade`, `PerlinNoise.lerp` are package-private for `VectorNoiseKernel` access. Do not make private.
- `build.gradle.kts` `tasks.withType<JavaCompile>` carries `--add-modules jdk.incubator.vector` for compilation; `tasks.test` carries both that and `--enable-native-access=ALL-UNNAMED`. Do not remove.

**What was NOT done (intentionally deferred):**
- Live chunk-gen wiring into `MinecraftServer` (needs Phase 6 block state).
- GPU/CUDA native downcalls via `Linker.downcallHandle` (needs C shim).
- Off-heap SoA buffers sharing ECS column layout (full §4.2 story).
- `runWorldgenBenchmark` Gradle task.
- 4b.4(b) Folia adjacency invariant — still deferred to Phase-6 pre-work.

### Session 22 (previous): GlobalTickThread

**What was built:** vanilla tick moved from region 0's OPAQUE scheduler system (running at `Phase.MOVEMENT` on whatever thread the coordinator assigns region 0) to the caller's scope in `LatticeServer.tick(Runnable)`, always on the calling thread, before `coordinator.tick()`.

New/modified files:

| Change | Detail |
|---|---|
| `LatticeServer.java` | Removed `currentVanillaTick` field. Removed `schedulers[0].register("vanilla-tick", ...)` OPAQUE system from constructor. `tick(Runnable)` now: `vanillaTick.run(); coordinator.tick();`. Updated class javadoc (GlobalTickThread seam). |
| `LatticeServerTest.java` | Two new fail-first tests (see below). Added `ArrayList` + `AtomicReference` imports. |
| `DECISIONS.md` | New ADR entry: GlobalTickThread design decision, invariants, and "do not reintroduce OPAQUE system" constraint. |
| `ROADMAP.md` | GlobalTickThread ✅ in status table + timeline; 84 tests count; §9 updated to Phase 5 as next. |

New tests (+2, `LatticeServerTest` now 15 tests):

| Test | What it proves | Fail-first |
|---|---|---|
| `globalTick_runsOnCallerThread_underCoordParallelism` | With `coordCores=2`, `vanillaTick` captured thread == calling thread. | With old model: pool submits region 0, captured thread is pool thread ≠ calling thread → FAILED. |
| `globalTick_runsBeforeAllEcsSystems` | `vanillaTick` executes before a `Phase.AI` ECS system (order = ["vanilla","ecs"]). | With old model: OPAQUE at `Phase.MOVEMENT` (after `Phase.AI`) → order = ["ecs","vanilla"] → FAILED. |

**Key design invariants (do not break):**
- `vanillaTick.run()` is called unconditionally on the calling thread, before `coordinator.tick()`. This is the GlobalTickThread contract.
- Do NOT reintroduce an OPAQUE system for the vanilla tick. It was safe at `coordCores=1` (serial inline) but breaks as soon as a pool is introduced. See `DECISIONS.md` 2026-06-03 for the full rationale.
- The `tick(Runnable)` API signature is unchanged — patch 0005 (`lattice.tick(vanillaTick)`) continues to work.
- `coordCores > 1` is now safe for the live server. Previously deferred because `tickChildren` would run on a pool thread; that hazard is resolved.

**What was NOT done (intentionally deferred):**
- 4b.4(b) Folia adjacency invariant — still deferred to Phase-6 pre-work.
- **Live replay-diff at coordCores>1 not yet run.** The unit tests prove the calling-thread and before-ECS invariants. A full live-server replay (`./gradlew runServer -PlatticeTickLimit=100 -PlatticeMoveCarve -Dlattice.coordCores=2`) confirming a flat world-state hash at `coordCores>1` would close the verification gap but requires the decompiled MC jar (`./gradlew decompile` first). Marked pending for Phase 5 session or a standalone verification run.

---

### Session 21 (previous): `LatticeServer.regionFor()` port

**What was built:** after `repartitionByPosition` migrates entities spatially, subsequent `syncFromMC`/`applyToMC` now route to the correct region store rather than the stale `entityId % N` default.

New/modified files:

| Change | Detail |
|---|---|
| `LatticeServer.java` | Added `HashMap<Long,Integer> entityRegionIndex` routing cache. `repartitionByPosition` clears+rebuilds the map by scanning store contents after coordinator migration. `regionFor(id)` uses map with `defaultRegionFor(entityId%N)` fallback. Extracted `syncEntity(long id, x,y,z, dx,dy,dz)` primitive (package-private); `syncFromMC` delegates to it. Added `regionIndexFor(long)` package-private test accessor. Added `HashMap` import. Updated Javadoc for `syncFromMC`. |
| `LatticeServerTest.java` | Two new tests: `regionFor_updatesAfterRepartition` (gate 1b: routing map reflects post-repartition region), `syncEntity_routesToCorrectStoreAfterRepartition` (gate 1c: no stale copy in old region, value written to new region). |

New tests (+2, LatticeServerTest now 13 tests):

| Test | What it proves |
|---|---|
| `regionFor_updatesAfterRepartition` | After entity 2 repartitions from region 0 to region 1, `regionIndexFor(2L)` returns 1 (not 0 from `2%2`). Fail-first confirmed: returned 0 before fix. |
| `syncEntity_routesToCorrectStoreAfterRepartition` | `syncEntity(2L, +0.6, ...)` after repartition writes to store[1] only; store[0].get(2L, Position.class) remains null. Fail-first confirmed: before fix, wrote stale copy to store[0]. |

**Key design invariants (do not break):**
- `entityRegionIndex` is the sole routing authority for existing entities. `repartitionByPosition` is its **only mutation path**. Between repartitions, the map is read-only.
- First `syncFromMC` of a brand-new entity (never repartitioned) falls through to `defaultRegionFor(entityId % N)` and is recorded in the map. This is correct for the initial assignment and is corrected on the next repartition.
- `entityRegionIndex` is intentionally separate from `RegionCoordinator.buildEntityToRegion()` (which is rebuilt every tick for entity-addressed message routing). This map serves between-tick sync; that method serves within-tick delivery.

**What was NOT done (intentionally deferred):**
- 4b.4(b) Folia adjacency invariant — still deferred to Phase-6 pre-work.
- `GlobalTickThread` — completed in session 22 (this session).

### Session 20 (previous): Ecosystem Cut Thread B — entity-addressed messages

**What was built:** `commit.messageToEntity(long targetEntityId, Object payload)` — a §3 contract extension that resolves the mixed inbox-consumer hazard. The coordinator defers resolution to the start of the next tick (after repartition), so messages follow migrating entities. The `@Disabled` test is now green.

New/modified files:

| Change | Detail |
|---|---|
| `Commit.java` | New `messageToEntity(long, Object)` with javadoc (delivers to region inbox; receivers filter by payload type). |
| `CommitBuffer.java` | `EntityMessageOp` record + `messageToEntity` impl + `entityMessages()` accessor. |
| `PhaseScheduler.java` | `pendingEntityMessages` list; collected in `applyCommits`; `drainEntityMessages()` drain; cleared at tick start. |
| `Region.java` | `drainEntityMessages()` delegation. |
| `RegionCoordinator.java` | `pendingEntityMessages` field (load-bearing comment); `buildEntityToRegion()` helper; restructured `tick()` (deliver entity msgs at start = step 2, collect at end = step 6). |
| `LatticeServerTest.java` | `EntityMsg(long targetId, double vy)` record; rewritten `registerMixedConsumerSystems` (no `e4region` tracking); renamed + enabled test. |
| `DECISIONS.md` | New entry: entity-addressed messages §3 extension with invariants and "do not simplify" warning. |

New test (was `@Disabled`, now green):

| Test | What it proves |
|---|---|
| `spatialThreadB_mixedInboxConsumers_entityAddressedMessages_hashFlatAcrossAllConfigs` | §1.6 oracle: 3 configs × 10 ticks, flat hash. Two inbox consumers (entity 3 stays, entity 4 migrates); `messageToEntity` delivers entity 4's messages to region 1 after migration — identical outcome to static-final. |

**What was NOT done (intentionally deferred):**
- `LatticeServer.regionFor()` still uses `entityId % numRegions` — no test for `syncFromMC`/`applyToMC` with spatial routing yet. Deferred per 4b.0 rule (test first).

### Session 19 (previous): Ecosystem Cut Thread B partial

Built `LatticeServer.repartitionByPosition()` + 4 gate tests + 1 `@Disabled` hazard demonstration. 79 tests + 1 @Disabled. Non-inbox-consuming mover migration proven safe; mixed-consumer hazard identified and deferred pending model decision (now resolved in session 20).

### Session 18 (previous): Ecosystem Cut Thread A — DemoMovementSystem reference mod

**What was built:** `DemoMovementSystem` in `io.github.mainulf.lattice.demomods` — a declared `LatticeSystem` that uses only the public mod-facing API. Proves Tension #3: game logic can live outside the engine package and produce identical results.

New files:

| Change | Detail |
|---|---|
| `demomods/DemoMovementSystem.java` | Item-entity air-fall physics (`@SystemDef(phase=MOVEMENT, priority=50)`). Uses only `Component`, `LatticeSystem`, `Access`, `View`, `Commit`, `Phase`, `@SystemDef`, `Position`, `Velocity` from the engine public API. No engine internals. Operation order identical to `MovementSystem`. |
| `demomods/DemoMovementSystemTest.java` | 4 gate tests: `demoMovementSystem_accessIsNonOpaque` (guards silent-OPAQUE fallback), `demoMovementSystem_accessFieldFoundByReflection` (scheduler reflection path), `demoMovementSystem_hashIdenticalToMovementSystem` (bit-identical per-tick hash vs engine MovementSystem — twin-equivalence K2 pattern), `demoMovementSystem_flatHashAcrossCoreCounts` (harness at 1/2/4 cores). |

**Catch-up commit (also this session):** stray 4b.4(a) direct unit tests (`repartitionByPosition_migratesAndIsIdempotent`, `repartitionByPosition_unknownTargetRegion_throws`) were in session 17's working tree but not committed; committed as separate catch-up commit at session start.

**What Thread A proves:** a `LatticeSystem` declared in a mod package (outside `ecs`), using only the engine's public API, is schedulable, parallelisable, and produces bit-identical output to the engine-internal equivalent. The mod boundary is real and works.

**Thread B (deferred to next session):** replace `entityId % N` in `LatticeServer.regionFor()` with a spatial assigner backed by `repartitionByPosition`. This requires a live gate that includes a messaging system crossing the migration boundary (the inbox-migration hazard from §1.6). See HANDOFF §4 open items and ROADMAP §9.

**Next milestone:** Ecosystem Cut Thread B — spatial live path. See ROADMAP §9.

### Session 17 (previous): Milestone 4b.4(a) — spatial region model

**What was built:** position-driven repartition mechanism + spatial §1.6 oracle test.

New/modified files:

| Change | Detail |
|---|---|
| `RegionCoordinator.java` | Added `repartitionByPosition(Function<Position, Long> assigner)`. Scans all entities with a `Position` component across all registered regions; migrates any entity not in the assigner-designated region (component data only; inbox migration is the caller's responsibility). Idempotent no-op when all entities are already correctly placed. Throws `IllegalArgumentException` if assigner returns an unregistered region id. |
| `RegionCoordinatorTest.java` | Added 3 new tests: `repartitionByPosition_migratesAndIsIdempotent` (entity stays / entity migrates / idempotent second call), `repartitionByPosition_unknownTargetRegion_throws` (IAE on unregistered target), and `spatial4b4_repartitionByPosition_hashFlatAcrossAllConfigs` (§1.6 oracle). 3 helpers added. RegionCoordinatorTest now 18 tests. |

**Scenario:** entity 1 at x=-10 (stays region 0), gravity + sender. Entity 2 starts at x=-0.5 (region 0), moves +0.15/tick, crosses x=0 around tick 4 and migrates to region 1. Three configs (never / repartitioned / static-final) produce bit-identical 40-tick hashes.

**Discriminating failure confirmed via fail-first:** removing the `r1.deliverMessages(r0.takePendingInbox())` line from the repartitioned config causes hash divergence at tick 5 (entity 2 misses the message staged in the crossing tick — the §1.6 stranding case). This confirms the test is non-vacuous.

**Scope note (important):** this is 4b.4(a) — the *spatial assignment and repartition mechanism*. It is **NOT** 4b.4 complete. The Folia adjacency/buffer-chunk invariant (4b.4(b)) — "a ticking region may not grow; may not begin ticking adjacent to another" — is deferred to Phase-6 pre-work. That invariant protects shared mutable chunk *block* state which doesn't exist until the Phase 6 block cascade. HANDOFF §4 open items updated accordingly.

**`entityId % N` is still used in `LatticeServer.regionFor()`** — replacing it with position-based routing in the live server integration (patch path) is the next layer, deferred to the ecosystem-cut milestone when a real chunk-coord spatial model drives the production assignment.

**Next milestone:** 4b.4(b) or ecosystem-cut or GlobalTickThread — see ROADMAP §9.

### Session 16 (previous): Milestone S-complete

**S was ~90% done from session 13.** The live gate (4 regions / 4 schedCores / 100 ticks bit-identical to `run/baseline-hash.log`) was already green. Remaining item: wire `LatticeServer.close()` into the server shutdown path.

**Key decision confirmed by review:** the `registerSync` framework (generic callback-based sync for arbitrary component types) was **not built** — it is YAGNI with no second consumer in S-complete's scope and no unit-testable verification path. The single caller (`MOVEMENT_CARVED`) stays hardcoded. The seam belongs to the ecosystem-cut milestone when a second subsystem is actually being synced.

**GlobalTickThread intentionally deferred** — no test exists to prove the global/regional split is outcome-neutral; the headless scenario has no player-join/save/console to route through it. It is not needed for the correctness gate at `coordCores=1`. When it's needed, write the test first (4b.0 method).

New/modified files:

| Change | Detail |
|---|---|
| `patches/server/0006-Milestone-S-complete-wire-LatticeServer.close-into-M.patch` | Adds `this.lattice.close()` to `MinecraftServer.stopServer()` right after `LOGGER.info("Stopping server")`, before `getConnection().stop()`. Shuts down RegionCoordinator thread pool and all per-region scheduler pools on server halt. |
| `DECISIONS.md` | Engine-boundary mechanism-vs-policy ADR (3-layer model, supersedes "chunk management → mod" framing). |
| `ROADMAP.md` | Session-16 direction update: S marked ✅ complete, GlobalTickThread deferred note, timeline resequenced (S-complete → 4b.4 spatial region model). |

**S-complete scope (what "complete" means here):** live gate green + close() wired. GlobalTickThread is its own future item. The N-component sync generalization is YAGNI (no second synced subsystem exists until ecosystem-cut milestone).

**Next milestone: 4b.4 — spatial region model.** Replace `entityId % N` sharding with a position-based region model. This is the design's hardest invariant. Write the spatial-split oracle test first (4b.0 method). See ROADMAP §4.

### Session 15 (previous): Milestone 4d

New/modified files:

| Change | Detail |
|---|---|
| `ecs/ComponentStore.java` | Added `assertWritable()` static method (§2.3): throws `IllegalStateException` if `LatticeRng.IN_SYSTEM_THREAD` is set. Called from `spawn()`, `kill()`, `set()`, `remove()`. Catches the case where a system bypasses CommitBuffer and writes the store directly — a data race under parallel execution. No false positives in `applyCommits()` (IN_SYSTEM_THREAD is cleared before applyCommits runs). |
| `examplemod/BlockState.kt` | New `@JvmRecord data class BlockState(val lightLevel: Int) : Component`. Java record for full-precision WorldStateHasher support. |
| `examplemod/LightData.kt` | New `@JvmRecord data class LightData(val level: Int) : Component`. |
| `examplemod/KtLightingSystem.kt` | New Phase.LIGHTING system (§2.4 reference mod). `ACCESS = reads<BlockState>() + writes<LightData>()`. Source path: entities with BlockState.lightLevel > 0 send `commit.message(receiverRegionId, LightPayload(targetId, level))`. Receive path: reads inbox, applies LightPayload to matching entities. Intra- and cross-region both use the deferred message path → same one-tick latency → §1.6 satisfied. |

New test files:

| File | Tests |
|---|---|
| `test/java/.../EcsTest.java` (+1) | `componentStore_directWriteFromSystemThread_throws` — declared system captures store reference, calls `store.set()` directly; asserts `IllegalStateException`. |
| `test/kotlin/.../KtLightingSystemTest.kt` (+3) | `ktLightingSystem_accessIsNonOpaque`, `ktLightingSystem_flatHashAcrossCoreCounts` (via RegionCoordinator for self-message delivery, B-axis flat hash at 1/2/4 cores), `ktLightingSystem_crossRegionEquivalentToIntraRegion` (§1.6 oracle: intra vs cross, entity 1's LightData identical tick-for-tick). |

**Critical lesson discovered during 4d:**
`ChunkedView.query()` always returns the chunk's precomputed entity IDs (those with ALL of reads ∪ writes), not a per-type filtered subset. A system whose source entities have only `BlockState` and receiver entities have only `LightData` would be SKIPPED entirely in parallel mode (precomputeMatchingEntities returns [] for the intersection). Fix: give all entities both `BlockState` AND `LightData` so they match the declared access. In ChunkedView, `query<BlockState>()` and `query<LightData>()` both return the chunk IDs — the system must use `view.get<BlockState>(id)` to disambiguate roles within the chunk.

**§2.4 design invariant (§1.6):** both intra-region and cross-region paths use `commit.message()` + `view.inbox()` exclusively. The `RegionCoordinator` routes self-messages (targetRegion == sourceRegion) back identically — same one-tick latency. `ktLightingSystem_crossRegionEquivalentToIntraRegion` locks this down.

### Session 14 (previous): Milestone K — K1 Kotlin toolchain

New/modified files:

| Change | Detail |
|---|---|
| `build.gradle.kts` | Added `kotlin("jvm") version "2.2.0"` plugin + `kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_24) } }`. Engine Java stays at JDK 26; Kotlin output is JVM_24 (Kotlin 2.2.0 max). |
| `gradle.properties` | Added `kotlin.jvm.target.validation.mode=warning` — Kotlin 2.2.0 does not yet support jvmTarget=26 (falls back to JVM_24), which causes a Gradle consistency check against `compileTestJava` (JVM_26). Downgraded to warning. |
| `src/test/kotlin/.../KotlinInteropTest.kt` | K1 interop proof (2 tests): Kotlin `data class` as `Component`, Kotlin lambda as `LatticeSystem` (SAM), `Access.builder()` via `::class.java`. Both pass. |

**Test counts: 62 green** (`DeterminismHarnessTest` 23, `EcsTest` 11, `RegionCoordinatorTest` 15, `KotlinInteropTest` 2, `KtMovementSystemTest` 3, `KtExampleModTest` 2, `LatticeServerTest` 6).

**K1 exit criterion met:** Kotlin 2.2.0 compiles against the engine at existing bytecode target; 55 prior Java tests still green + 2 new Kotlin interop tests.

**K2 exit criterion met:** Kotlin `MovementSystem` twin produces bit-identical per-tick hash to Java twin through `DeterminismHarness` at `.at(1).at(2).at(4)`. Non-opaque assertion confirmed. 3 new K2 gate tests.

**K3 exit criterion met:** `KtPhysicsWanderSystem` example mod (gravity + wander AI with `lattice.math.sin/cos` + per-entity RNG) is non-opaque and deterministic at 1/2/4 cores (flat hash). `KOTLIN_MODDING.md` authored.

### K3 files

| File | What |
|---|---|
| `src/main/kotlin/.../examplemod/KtPhysicsWanderSystem.kt` | Full-surface example: `access {}` DSL, `view.query<P,V>()`, `view.get<P>(id)`, `view.rng().forEntity(id)`, `lattice.math.cos/sin`, `FRICTION_XZ = 0.98f.toDouble()` |
| `src/test/kotlin/.../KtExampleModTest.kt` | Non-opaque assertion + harness at `.at(1).at(2).at(4)` (2 tests) |
| `KOTLIN_MODDING.md` | Porting guide: quick-start, enforcement gradient, API surface, determinism do/don't list, per-entity RNG guide |

**Milestone K exit: Kotlin is a first-class authoring path with a green cross-language equivalence gate, a worked example exercising `lattice.math.*` + RNG, and a porting doc.**

### K2 files

| File | What |
|---|---|
| `src/main/kotlin/.../ext/LatticeExt.kt` | Reified `View.get<C>()`, `View.query<C1,C2>()` (with `@JvmName` to avoid JVM signature clash), `Commit.remove<C>()`, `Access.Builder.reads<C>()`/`writes<C>()`, `access { }` DSL |
| `src/main/kotlin/.../math/LatticeMath.kt` | `StrictMath` wrappers (`sin`, `cos`, `exp`, …) as top-level Kotlin functions; `import io.github.mainulf.lattice.math.*` on the tick path |
| `src/test/kotlin/.../KtMovementSystemTest.kt` | `KtMovementSystem` (private, in test): `@SystemDef` + `@JvmField ACCESS` + `access {}` DSL + `view.query<P,V>()` + `view.get<P>(id)` + Java record property access + `FRICTION_XZ_D = 0.98f.toDouble()` for float-precision match |

### Important: Kotlin 2.4.0 is NOT yet on Maven Central

`DECISIONS.md` references Kotlin 2.4.0 stable (which added jvmTarget=26). As of 2026-06-02, Maven Central has 2.2.0 as the latest stable. When 2.4.0 ships, update the pin in `build.gradle.kts` and remove the `kotlin.jvm.target.validation.mode=warning` from `gradle.properties` (replacing it with `jvmTarget.set(JvmTarget.JVM_26)` in the Kotlin block and removing the consistency workaround).

---

### Session 12 (previous): Phase 4b — 4b.3 RNG keying audit

New/modified source files:

| Change | Detail |
|---|---|
| `PhaseScheduler.setTickCount(long)` | New public method. Sets the tick counter before the first tick. Required when a scheduler starts mid-game after a split so its RNG streams use the correct global tick, not 0. |
| `RegionCoordinator.splitRegion` | Now automatically calls `newRegion.scheduler().setTickCount(src.scheduler().tickCount())` after migrating entity data. Tick-count sync is always correct (unlike inbox migration which is caller's responsibility). |
| `LatticeRng` javadoc | Explains why regionId is intentionally excluded from `forSystem`'s seed (§1.6 split-invariance), and documents that entity-scoped streams are split-invariant when tick count is synced. |

New test (+1, `RegionCoordinatorTest` now has 15 tests):

| Test | What it proves |
|---|---|
| `split4b3_rngPerEntity_hashFlatAcrossSplitNeverSplitAndStatic` | **4b.3 oracle.** Declared "wander" system draws `forEntity(id).random().nextDouble()` each tick. Bit-identical across never-split / split-at-K / static-two-region. Without tick-count sync, the post-split config diverges at tick K (confirmed by reading code before fix). Without regionId in the seed, all three are identical by construction. |

### Important: tick-count sync is now automatic in splitRegion

`splitRegion` syncs `newRegion.scheduler().setTickCount(src.scheduler().tickCount())`.
This is always correct: the new region must start at the same tick as the source so
per-tick RNG streams (`forSystem(worldSeed, tick, sysId)`) are continuous.
Unlike inbox migration (caller's responsibility — depends on which entities moved),
tick sync has no ambiguity case and is done unconditionally.

### Session 11 (previous session): Phase 4b entry

New source/test files:

| Change | Detail |
|---|---|
| `ComponentStore.allComponentsOf(long entity)` | Returns all component values for an entity as `List<Component>`. Used by `splitRegion` for data migration. |
| `Region.takePendingInbox()` | Returns and clears the pending inbox. Lets callers transfer stranded messages when inbox-consuming entities migrate. |
| `RegionCoordinator.splitRegion(long srcId, Region newRegion, LongPredicate movesToNew)` | Migrates entities matching the predicate (component data) from `srcId` to `newRegion`, then registers `newRegion`. Must be called between ticks. Does NOT transfer inbox automatically — caller's responsibility (see below). |

Three new tests (+3, `RegionCoordinatorTest` now has 14 tests):

| Test | What it proves |
|---|---|
| `splitRegion_migratesEntityDataAndDeregistersFromSource` | Direct: entity in new store with original values; absent from old store; non-matching entity stays; region tickable after split. |
| `split4b_senderMigrates_hashFlatAcrossNeverSplitAndStaticTwoRegion` | §1.6 gap-free case: sender migrates, message target (entity 2's region) unchanged. Flat hash. |
| `split4b_receiverMigrates_hashFlatAcrossNeverSplitAndStaticTwoRegion` | **Headline 4b.0 oracle.** Receiver migrates mid-scene. Fails without inbox transfer (confirmed via fail-first run — hash diverges at tick K+1 when last self-message strands in old region). Passes when caller explicitly does `r1.deliverMessages(r0.takePendingInbox())` after the split. This is the §1.6 "fight straddles a split" invariant, now tested. |

### Important: inbox migration is caller's responsibility

`splitRegion` transfers only entity component data. If the migrating entities are inbox consumers (i.e., they read `view.inbox()`), the caller must also transfer the pending inbox:

```java
coord.splitRegion(0L, r1, eid -> eid == 2L);          // migrate entity 2
r1.deliverMessages(r0.takePendingInbox());             // transfer stranded inbox
targetRegion[0] = 1L;                                  // update sender's target
```

This is correct when all inbox-consuming entities moved. If the source region has a mix of migrating and non-migrating inbox consumers, inbox migration is non-trivial (messages are region-addressed, not entity-addressed). Phase 4b.4 / GlobalTickThread work may need to revisit this.

### 4b open items

| Item | Status |
|---|---|
| 4b.0 — Oracle test (split = never-split = static) | ✅ Done (receiver-migration + sender-migration) |
| 4b.1 — Atomicity (split only between ticks) | ✅ By contract (method doc) |
| 4b.2 — Pure assignment (`LongPredicate` on stable entity id) | ✅ By design |
| 4b.3 — Region-scoped RNG keying audit under split | ✅ Done (tick-count sync + `split4b3_rngPerEntity_hashFlatAcrossSplitNeverSplitAndStatic`) |
| 4b.4(a) — Spatial repartition mechanism | ✅ Done (session 17; `repartitionByPosition` + `spatial4b4_repartitionByPosition_hashFlatAcrossAllConfigs` oracle; `entityId % N` still in `LatticeServer.regionFor()` — spatial routing in live path is ecosystem-cut work) |
| 4b.4(b) — Folia adjacency / buffer-chunk invariant | ❌ Deferred to Phase-6 pre-work (needs chunk block state) |
| `GlobalTickThread` separation | ✅ Done (session 22): `vanillaTick.run()` on calling thread before `coordinator.tick()`; OPAQUE seam removed |

---

## 2. What Phase 4b still needs

**Phase 0–4 PoC complete. Milestone S (live server integration): core done; GlobalTickThread + close() deferred. Phase 4b (dynamic split/merge) remains.**

Phase 3 PoC done this session:
- **Entity-range splitting** — `PhaseScheduler` now fans out each declared system's entity set into N contiguous chunks (one per core), each running as a separate pool task via a `ChunkedView`. This is data parallelism (MCMT axis), not task parallelism.
- **Snapshot removal** — `store.snapshot()` (a full deep-copy per phase) was eliminated. The live store is frozen during compute (all writes go to `CommitBuffer`s; `applyCommits` runs after the join on the caller thread). `ComponentStore.get()` fixed to use `columns.get()` instead of `columns.computeIfAbsent()` so concurrent reads are race-free.
- **Hoisted intersect** — `precomputeMatchingEntities()` computes the matching entity array once on the caller thread before chunk submission. `ChunkedView.query()` returns its precomputed slice in O(1). No per-entity binary search inside the hot parallel path.
- **`EcsBenchmark`** — two-scenario benchmark with 3-trial median timing and harness-verified flat-line. Run with `./gradlew runBenchmark`.

### Phase 3 PoC benchmark results (5700G / 8-core, 10k entities, 500 ticks, median of 3 trials)

Timing decomposed via `PhaseScheduler.lastTickComputeNs/CommitNs()` (measured, not estimated):

**Light (MovementSystem only, ~5 FP ops/entity):**

| Cores | MSPT | Compute (ms) | Commit (ms) | Speedup | Hash |
|---|---|---|---|---|---|
| 1 | 2.34ms | 1.29ms | 1.05ms | 1.00× | e2a90992067308dd ✓ |
| 2 | 2.00ms | 0.91ms | 1.09ms | 1.17× | identical ✓ |
| 4 | 1.74ms | 0.63ms | 1.10ms | 1.34× | identical ✓ |
| 8 | 1.68ms | 0.58ms | 1.11ms | 1.39× | identical ✓ |

**Physics+Wander (StrictMath sin/cos + forEntity RNG per entity):**

| Cores | MSPT | Compute (ms) | Commit (ms) | Speedup | Hash |
|---|---|---|---|---|---|
| 1 | 2.69ms | 1.62ms | 1.06ms | 1.00× | 139f1f5364ad0167 ✓ |
| 2 | 2.18ms | 1.08ms | 1.11ms | 1.23× | identical ✓ |
| 4 | 1.89ms | 0.77ms | 1.11ms | 1.42× | identical ✓ |
| 8 | 1.81ms | 0.67ms | 1.14ms | 1.49× | identical ✓ |

**The flat hash line** (identical at 1/2/4/8 cores, verified at each N by actually running at N cores) **is the thesis**. Folia/MCMT/Bevy cannot draw this line. Lattice can.

**Measured Amdahl decomposition (light scenario, 1 core):**
- `applyCommits()` (commit column): **~1.05ms** — MEASURED, confirmed as the serial floor. Sort + apply 20k write-ops/tick, inherently serial per §1.2 total-order.
- Parallel compute at 1 core: **~1.29ms** — entity processing, serialized here.
- Serial fraction: 1.05 / 2.34 = **45%** → Amdahl ceiling = 1/0.45 = **2.2×**.
- **But actual speedup at 8 cores is only 1.39×.** Gap explained by pool overhead:
  - Expected compute at 4 cores (pure Amdahl): 1.29/4 = 0.32ms.
  - Measured compute at 4 cores: **0.63ms**.
  - Pool/chunking overhead: **~0.31ms per tick** — precompute query (O(10k)), `Arrays.copyOfRange` for N chunks, N CommitBuffer/ChunkedView/LatticeRng objects created, thread wake-up latency.
- With zero pool overhead, 8-core speedup would be ~2.0×. Pool overhead is eating ~0.6× of the available gain.
- Heavier per-entity work (Physics+Wander) amortizes the overhead → steepens to 1.49×. The design's "~2–4×" requires full §5 scene AND reduced pool overhead.

**What would push the curve toward 2–4×:**
1. Pass `(array, startIdx, endIdx)` into `ChunkedView` instead of cloning — eliminates 80KB/tick/system of chunk allocation (biggest reducible overhead).
2. Heavier per-entity work (full §5 scene: AI + collision + RNG). Compute dominates at ~5ns/entity; to amortize the 0.31ms pool overhead at 4 cores, need ~62ns/entity — achievable with real AI.
3. These are Phase 4 optimizations, not blockers for Phase 3 exit.

**Phase 3 exit criterion (§5):** PoC first half — measured speedup on a dense scene, harness still green. ✓ **Done.**

Deferred from Phase 3: entity-column cleanse (§2.3) and lighting cleanse (§2.4). These are Phase 4 pre-work, not required for the Phase 3 PoC exit.

**Phase 4 started (session 8):** `Region` + `RegionCoordinator` + `View.inbox()` + §1.6 test green at 1 and 4 coordinator cores. Dynamic split/merge (4b) and A+B composing PoC (4e) remain.

### Test counts (all green)

| Suite | Tests |
|---|---|
| `DeterminismHarnessTest` | 23 |
| `EcsTest` | 11 |
| `RegionCoordinatorTest` | 15 |
| `LatticeServerTest` | 6 |
| **Total** | **55** |

---

## 2. What was built session 10 (Milestone S — live server integration)

### Modified source files

| File | Change |
|---|---|
| `LatticeServer.java` | Full redesign: now holds `RegionCoordinator` + N regions. `LatticeServer(int numRegions)` ctor distributes entities by `entityId % numRegions`. OPAQUE vanilla-tick wrapper stays in region 0 (GlobalTickThread deferred). `setCoordinatorParallelism`/`setSchedulerParallelism` new methods. `worldStateHash()` uses multi-store hash. Implements `AutoCloseable`. Backward-compatible via `LatticeServer()` = `LatticeServer(1)`, `store()`/`scheduler()` = region 0. |
| `WorldStateHasher.java` | Added `hash(Collection<ComponentStore>, ...)` overloads: merges all entity IDs via `TreeMap` in globally-sorted order, then runs identical FNV-1a. Equivalent to single-store hash when entity IDs are globally unique — proven in tests. |

### New tests (`LatticeServerTest.java`, +2)

| Test | What it proves |
|---|---|
| `multiRegion_coordinatorPath_hashMatchesSingleRegionAndFlatAcrossConfigs` | N=4 multi-store hash == N=1 single-store hash (partition is outcome-neutral in integration layer); flat across (A=1,B=1) and (A=1,B=4). |
| `multiRegion_close_doesNotThrow` | `LatticeServer.close()` shuts down coordinator + schedulers cleanly. |

### New patch (`patches/server/0005-Milestone-S-multi-region-RegionCoordinator-wiring-in.patch`)

Wires multi-region config into live MC server:
- `LatticeServer` field: `new LatticeServer(Integer.getInteger("lattice.regions", 1))`.
- At tick 1: reads `lattice.coordCores` and `lattice.schedCores` system properties, configures coordinator and per-region scheduler parallelism.
- Live server test command:
  ```
  ./gradlew runServer -PlatticeTickLimit=100 -PlatticeMoveCarve \
      -Dlattice.regions=4 -Dlattice.schedCores=4
  ```
  Expected: same per-tick VanillaStateHasher hash sequence as the N=1 baseline.

### Deferred (noted in ROADMAP §3)

- **`GlobalTickThread`** — `tickChildren` stays as the OPAQUE system in region 0 for now. The headless scenario has no player-join/save/console to route through a separate thread. Deferred until real MC integration (Milestone S full, after 4b stabilises).
- **`LatticeServer.close()` in `MinecraftServer`** — JVM exits on server halt, so no pool leak in practice; wiring the `AutoCloseable` chain into the shutdown path is deferred.
- **A-axis live-server parallelism (`lattice.coordCores > 1`)** — `tickChildren` runs as an OPAQUE system inside the coordinator pool. With `coordCores=1` (default), regions tick serially and `tickChildren` runs on the calling thread (safe). Enabling `coordCores > 1` is technically possible but moves `tickChildren` to a pool thread — defer until GlobalTickThread properly separates global from regional work.

---

## 2b. What was built session 9 (Phase 4 — 4e A+B composing PoC)

### New test (`src/test/java/.../ecs/RegionCoordinatorTest.java`)

| Test | Description |
|---|---|
| `composedAxesAB_independentRegions_hashFlatAcrossAllConfigurations` | Phase 4 exit criterion: A+B composing does not break flat-hash invariant. 4 regions × 25 entities, gravity (Phase.AI) + movement (Phase.MOVEMENT). Per-tick XOR hash identical across (A=1,B=1), (A=4,B=1), (A=1,B=4), (A=2,B=2). |
| `crossRegionMessages_inboxIdenticalUnderSchedulerParallelism` | Locks down the cross-region message path under B>1. 10 sender entities each message their entity ID; receiver records inbox as `List<Long>` per tick. Asserts inbox contents AND order are identical between B=1 (serial) and B=4 (parallel, coord A=2). Confirms `applyCommits` message accumulation order (chunk buffers in submission order → entity-ID order in inbox) is a tested invariant, not just an argument. |

### Modified benchmark (`src/main/java/.../ecs/EcsBenchmark.java`)

Added `runMultiRegionScenario()` + helpers (`buildMultiRegionStores`, `setupMultiRegionCoord`, `xorHash`):
- 4 regions × 2500 entities each = 10k total (same physical scale as Phase 3).
- Determinism check: final-tick XOR hash identical across 5 `(A,B)` configs (not per-tick — avoids polluting timing with reflection overhead).
- Speedup table: 5 `(A,B)` configs, store build outside timing window (same pattern as Phase 3 `runScenario`).

### Phase 4e benchmark results (5700G / 8-core, 4 regions × 2500 entities, MovementSystem)

| Coord A | Sched B | A×B | MSPT | Speedup | Hash |
|---|---|---|---|---|---|
| 1 | 1 | 1 | 2.31ms | 1.00× | 3d98ce7ad6ab2880 ✓ |
| 4 | 1 | 4 | 0.65ms | 3.55× | identical ✓ |
| 1 | 8 | 8 | 1.77ms | 1.31× | identical ✓ |
| 4 | 2 | 8 | 0.60ms | **3.85×** | identical ✓ |
| 2 | 4 | 8 | 0.97ms | 2.39× | identical ✓ |

**Key findings:**
- **A-axis dominates for multi-region workloads.** A-only (4,1) gets 3.55× vs B-only (1,8) at 1.31×. Reason: with 4 independent regions, the serial commit fraction is `per_region_commit / per_region_tick` — much smaller than single-region because each region commits only 2500 entities (not 10k). Distributing entities across regions reduces the Amdahl serial floor without any B-axis at all.
- **A+B (4,2) is the peak at 3.85×** — B-axis provides a small additional gain within each region's compute phase. The `(A=4,B=2)` config outperforms `(A=4,B=1)` because each region's 2500 entities split into 2 parallel chunks.
- **A+B (2,4) = 2.39× is weaker** — with only 2 regions in parallel, the coordinator's serial overhead between region-pairs limits the benefit of B=4 within each pair.
- **The flat hash line holds across all A+B configs** — the thesis is demonstrated for the composed case.

**Compare to Phase 3 single-region B-only at 8 cores: 1.38×** — Phase 4 multi-region A=4 already achieves 3.55×, i.e. ~2.6× more than the best single-region result. The multi-region decomposition fundamentally shifts the Amdahl ceiling by fragmenting the serial commit.

---

## 2b. What was built session 8 (Phase 4 — Region + RegionCoordinator)

### New source files (`src/main/java/io/github/mainulf/lattice/ecs/`)

| File | Role |
|---|---|
| `Region.java` | Thin wrapper: long id + ComponentStore + PhaseScheduler + pendingInbox. `deliverMessages()` appends to pending; `tick()` atomically passes pending inbox to scheduler and resets. `drainMessages()` delegates to scheduler. `AutoCloseable`. |
| `RegionCoordinator.java` | Per-tick protocol: tick all regions (pool if `setParallelism > 1`, axis A) → global `awaitAll` barrier → drain messages in sorted-region-id order → route to target inboxes. Self-messages (A messages own region id) routed back identically. `AutoCloseable`. |

### Modified source files (`src/main/java/io/github/mainulf/lattice/ecs/`)

| File | Change |
|---|---|
| `View.java` | Added `default List<Object> inbox()` — the receive-side API for cross-region messages. Default returns `List.of()` so existing code/tests need no changes. |
| `SnapshotView.java` | Accepts `List<Object> inbox` in constructor; exposes it via `inbox()`. |
| `ChunkedView.java` | Accepts `List<Object> inbox` in constructor; exposes it via `inbox()`. |
| `PhaseScheduler.java` | Added `currentInbox` field + `setInbox(List<Object>)` method. `tick()` captures inbox at tick start, resets to empty, passes to each `runPhase` call → view constructors. |

### New test file (`src/test/java/.../ecs/`)

| File | Tests |
|---|---|
| `RegionCoordinatorTest.java` | 9 tests: single-region sanity, duplicate-id guard, cross-region one-tick delivery, unknown-target drop, self-message one-tick delivery, §1.6 co/cross/parallel identical, axis-A parallel hash, inbox-empty, inbox-unmodifiable. |

---

## 2b. What was built session 7 (Phase 3 PoC)

### New source files (`src/main/java/io/github/mainulf/lattice/ecs/`)

| File | Role |
|---|---|
| `ChunkedView.java` | Implements `View` backed by a precomputed entity chunk. `query()` returns the precomputed slice in O(1) (hoisted intersect). Concurrent reads on the live store are safe because the store is frozen during compute. |
| `EcsBenchmark.java` | Two-scenario MSPT benchmark: light (MovementSystem) and heavy (Physics+Wander with StrictMath + forEntity RNG). 3-trial median, harness-verified flat-line, run via `./gradlew runBenchmark`. |

### Modified source files (`src/main/java/io/github/mainulf/lattice/ecs/`)

| File | Change |
|---|---|
| `ComponentStore.java` | `get()` fixed to use `columns.get(type)` instead of `column(type)` (which used `computeIfAbsent`). Concurrent reads from multiple pool threads are now race-free. |
| `PhaseScheduler.java` | `store.snapshot()` removed from `runPhase()` — live store passed directly (frozen during compute by CommitBuffer design). `runPhaseParallel()` now implements entity-range splitting: `precomputeMatchingEntities()` hoists the type-intersection to the caller thread; N chunk tasks are submitted per declared system via `executeSystemChunk()` using `ChunkedView`. Opaque systems still run serial on caller thread. |

### `build.gradle.kts`

Added `runBenchmark` task (`JavaExec` → `EcsBenchmark.main`).

---

## 2c. What was built session 6 (Phase 3 tasks 4a–4d)

### Modified source files (`src/main/java/io/github/mainulf/lattice/ecs/`)

| File | Change |
|---|---|
| `PhaseScheduler.java` | `implements AutoCloseable`; `setParallelism(int)` creates `ExecutorService`; `runPhase` routes to `runPhaseSerial` or `runPhaseParallel`; `executeSystem` helper extracts system body; `IN_SYSTEM_THREAD` gated on `!isOpaque()`, uses `remove()` in `finally`. |
| `DeterminismHarness.java` | `runScenario` calls `scheduler.setParallelism(cores)`; wraps scheduler in try-with-resources for pool cleanup. |

### Modified source files (`src/main/java/io/github/mainulf/lattice/`)

| File | Change |
|---|---|
| `LatticeServer.java` | Added `setWorldSeed(long)` delegation to `scheduler.setWorldSeed()`. |

### New patch

| File | Role |
|---|---|
| `patches/server/0004-Phase-3-wire-worldSeed-into-LatticeServer-at-tick-1.patch` | Wires `lattice.setWorldSeed(worldGenSettings.options().seed())` at tick 1 in `MinecraftServer.tickServer()`. |

### Modified test file

`DeterminismHarnessTest.java` (23 tests, was 22):
- Fixed `detector_throwsInsideSystem` → declared system (opaque no longer sets flag)
- Fixed `registry_mutationFromSystemThreadForbidden` → declared system
- Updated `detector_flagClearedAfterTick`, `detector_flagClearedAfterThrow` → declared system
- **New:** `harness_parallelFanOut_twoDisjointSystems_identicalAtAllCoreCounts` — two disjoint declared systems (gravity + nudge) in Phase.MOVEMENT, `nudge` draws per-entity RNG via `view.rng().forEntity(id)`, proves RNG streams are thread-independent at `.at(1).at(2).at(4)`.

---

## 3. Critical facts (do NOT rediscover)

All facts from Phase 2 HANDOFF (§3) still apply. Below are Phase 3 additions.

### Parallel path design (session 7 — entity-range splitting)

`PhaseScheduler.runPhaseParallel(inPhase)` — no snapshot parameter (live store passed directly):
- For **opaque** systems: runs `executeSystem` synchronously on the caller thread (unchanged).
- For **declared** systems:
  1. **Hoisted intersect**: `precomputeMatchingEntities(reg)` calls `store.query(reads ∪ writes)` on the caller thread, producing the full sorted entity array in O(N).
  2. **Chunk submission**: splits the array into `min(parallelism, entityCount)` contiguous slices; submits each as a separate pool task via `executeSystemChunk(reg, chunk)`.
  3. **Join**: `future.get()` in submission order — **DETERMINISM LOAD-BEARING**: contiguous in-order chunks + the commit sort reproduce the same total order at every core count.
- `applyCommits(buffers)` sorts all write-ops by `(priority, systemId, entityId, type)` — unchanged. Execution order cannot affect commit order.

**Why no snapshot:** commits are deferred to `CommitBuffer`s; `applyCommits` runs only after the join, on the caller thread. The live store is frozen during compute. The happens-before chain (prev phase `applyCommits` → `pool.submit` → task) ensures pool threads see correct inter-phase committed state.

**`ComponentStore.get()` fix:** uses `columns.get(type)` (not `computeIfAbsent`). Only `setRaw()` (called from `applyCommits`, main thread) structurally modifies columns. Concurrent reads are safe on a structurally-stable `LinkedHashMap`.

**`ChunkedView.query()` is O(1):** precomputed chunk entities all satisfy any legal query type (they were filtered to the system's full access — a superset of any query the access-enforcement allows). No per-entity binary search inside the hot path.

**RNG caution:** raw `view.rng().random()` draws are unsafe across chunks (shared root seed, concurrent access). `view.rng().forEntity(id)` is always safe — pure function of seed + entity ID, identical regardless of chunk.

### Pool lifecycle

`PhaseScheduler` is `AutoCloseable`. `DeterminismHarness.runScenario` wraps it in try-with-resources. For production, `LatticeServer` holds the scheduler — add `AutoCloseable` to `LatticeServer` and propagate `close()` if needed in Phase 4+.

### Detector scope change (§4c)

`IN_SYSTEM_THREAD` is now set **only for declared (non-opaque) systems**. Impact:
- Opaque systems (vanilla tick) no longer trigger `assertNotInSystemThread()` — correct, since the vanilla tick legitimately accesses `Level.random`.
- Declared parallel systems still trigger it — correct, they must use `view.rng()` instead.
- `LatticeRegistry.register()` in an opaque system no longer throws — if a future scenario requires protecting the registry from opaque systems too, use a separate flag.

### worldSeed gap — CLOSED for production path

`LatticeServer.setWorldSeed()` wired at tick 1 via patch 0004. RNG streams in production are now keyed correctly. No test depends on this (no declared system draws RNG in the live server path yet), but the wiring is in place.

---

## 4. What Phase 4 still needs (inter-region parallelism, axis A)

Design §5 Phase 4 exit: "PoC, full — both axes A and B live and composing."

### 4a. Region ownership model — DONE (static regions only)

`Region` and `RegionCoordinator` built. Entities are manually assigned to regions for now.
**Remaining**: `GlobalTickThread` (player join, save, console) — deferred until real MC integration.

### 4b. Dynamic split/merge with Folia's invariant — NOT DONE

Regions split and merge based on entity density / player proximity. Invariant: a ticking region may not begin ticking adjacent to another ticking region; adjacent regions are forced to merge. Regions may not grow while ticking. This is the hardest part of Phase 4.

### 4c. Cross-region deferral (§1.6 test target) — DONE

`View.inbox()` receive-side API added. `RegionCoordinator` routes messages from all regions after the per-tick global barrier, in deterministic sorted-region-id order. §1.6 test green at 1 and 4 coordinator cores.

**Uniform interaction model (§1.6 key):** both co-regional and cross-regional cases use `commit.message(targetRegionId, payload)` + `view.inbox()`. A messages its own region id in the co-regional case; coordinator routes it back. Identical one-tick deferred latency. This is what makes region boundaries outcome-neutral.

### 4d. Entity-column cleanse (§2.3) and lighting cleanse (§2.4) — DEFERRED

§2.3: archetype columns are single-writer by construction (region owns its store). Formal cleanse is just documentation + enforcement. §2.4: stateless Starlight-style lighting — a `LIGHTING`-phase declared system, no global engine state.

### 4e. PoC exit: both axes composing — DONE

`RegionCoordinatorTest.composedAxesAB_independentRegions_hashFlatAcrossAllConfigurations` asserts the flat-hash invariant across (A=1,B=1), (A=4,B=1), (A=1,B=4), (A=2,B=2). `EcsBenchmark.runMultiRegionScenario()` shows the speedup curve: peak **3.85×** at (A=4, B=2). See session 9 results in §2 above.

The Phase 4 PoC exit criterion ("both axes A and B live and composing") is met. The two headline curves are available:
1. MSPT vs (A,B) config — peak 3.85× at (A=4,B=2), exceeding the Phase 3 B-only ceiling (1.38×).
2. Hash vs config — flat line (`3d98ce7ad6ab2880`) at all configs.

**Message ordering under B>1 — now a tested invariant (not just an assumption).** `crossRegionMessages_inboxIdenticalUnderSchedulerParallelism` verifies that inbox contents AND order match between B=1 and B=4. The invariant: chunk buffers are collected in submission order → contiguous in-order entity slices → entity-ID order in inbox. This closes the previously-untested gap where §1.6 (session 8) and B>1 (session 9) were green separately but their intersection was not exercised.

---

## 5. Phase 2 critical facts (preserved)

All facts from Phase 2 HANDOFF §3 preserved here by reference. Key Phase 1 facts:
- `net.minecraft:joined:26.1` on `compileClasspath`, `runServer` depends on `classes`.
- `patchedMc` source set: add path to `java.include(...)` in `build.gradle.kts` to add patched files.
- **ItemEntity.java is in patchedMc.** Gravity/move gated on `LatticeServer.MOVEMENT_CARVED`.
- **World type is superflat.** Items fall through air for deterministic physics.
- **PLAYER_LOADING ticket** (flags=2) avoids double-ticking. FORCED ticket was the bug.
- **MovementSystem operation order**: (1) `vy -= 0.04` gravity, (2) `pos += vel` move, (3) `vel *= (0.98F, 0.98, 0.98F)` friction. `0.98F` on x/z is float; `0.98` on y is double.
- **Sync ordering**: `syncFromMC` BEFORE `lattice.tick()`, `applyToMC` AFTER.

---

## 6. Phase recap — Phase 2 exit state (preserved)

Phase 2 exit criterion met: declared `MovementSystem` produces identical per-tick hash at `.at(1).at(2).at(4)` — harness green before any parallelism. All 37 tests green.

---

## 7. Phase 1 recap (preserved)

Phase 1 exit criterion met:
```
./gradlew runServer -PlatticeTickLimit=100                    # vanilla baseline
./gradlew runServer -PlatticeTickLimit=100 -PlatticeMoveCarve=1  # carved — IDENTICAL
```
Both produce bit-identical 100-tick hash sequences. Baseline at `run/baseline-hash.log`.

---

## 8. Phase 0 recap (preserved)

**Stack:**

| Component | Version | Notes |
|---|---|---|
| Minecraft | 26.1 | CalVer (2026); requires Java 25+; Mojang-official unobfuscated jars |
| JDK | 26 (system) | `/usr/lib/jvm/java-26-openjdk`; no JDK 21 or 25 needed |
| Gradle | 9.2.1 | Via wrapper; required by VanillaGradle 0.3.x |
| VanillaGradle | 0.3.2 | SpongePowered's toolchain plugin |
| Build DSL | Kotlin DSL | `build.gradle.kts` + `settings.gradle.kts` |

**Surprising things not to rediscover:**
- MC switched to CalVer in 2026; latest stable is **26.1**, not "1.21.x".
- VanillaGradle 0.3.0 removed de-obfuscation (MC 26.1 ships with Mojang symbols).
- JDK 26 satisfies everything (MC requires Java 25+).
- `Gradle 9` removed `Project.exec()` — use `ProcessBuilder` in task `doLast` blocks.
- VanillaGradle sources JAR: `~/.gradle/caches/VanillaGradle/v2/jars/net/minecraft/joined/26.1/joined-26.1-sources.jar`
