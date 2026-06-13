# Lattice

A greenfield multicore-native Minecraft Java mod loader. Not Fabric/Forge-compatible — built from scratch around a determinism-first, borrow-checker-grade concurrency contract.

## What it is

The thesis: **A + B + C + D simultaneously**, where no prior system takes all four.

- **A** — spatial parallelism (Folia-style region ownership)
- **B** — system parallelism (Bevy-style declared access contract)
- **C** — off-tick parallelism (C2ME-style fenced generation/IO)
- **D** — determinism — core-count-and-schedule-invariant. Same seed + inputs → identical world state at any thread count, always.

The mechanism: a **compute/commit phase split**. Every system is a pure function `(frozen snapshot, derived RNG) → write_set`. Systems read the same pre-phase snapshot; writes stage thread-locally and commit in a deterministic total order `(phase, priority, region, entity, component)`. Data races are unrepresentable by construction, not merely unobserved.

See [`lattice-design.md`](lattice-design.md) for the full architecture.

---

## Honest status (2026-06-12)

**What exists and works:**

| Layer | State |
|---|---|
| ECS kernel (`PhaseScheduler`, `Commit`, `RegionCoordinator`, `LatticeRng`, `WorldStateHasher`, `DeterminismHarness`) | ✅ Real, solid, 168 tests green |
| Java + Kotlin mod authoring API (`Component`, `Access` DSL, `View`, reified extensions, `lattice.math.*`) | ✅ Cross-language hash equivalence gated |
| Live server seam (`LatticeServer`, `replayDiff` oracle) | ✅ Ten item-entity subsystems carved (§2.1–§2.9): movement/friction, lifetime, pickup delay, fluid movement, fire ticks, fire/lava/explosion/cactus damage, void kill, block-write (`BlockCopySystem`) — all PASS 30/30 at 1-core and 4-regions/4-schedCores |
| Per-region frozen block snapshots (`RegionBlockSnapshot`, `BlockSource`) | ✅ Each region captures only its owned chunks; `applyBlockWrite` keeps engine storage consistent with block writes; `beginTick()` preserves owned section data across ticks; `BlockSource` is MC-free in the kernel |
| §2.3 Position + Velocity authority flip | ✅ `seedPositionOnce`/`seedVelocityOnce` guard prevents MC re-sync overwriting ECS-committed values; ECS owns both components after first tick |
| §3.3/§3.4 scheduler enforcement | ✅ `Access.OPAQUE` → serial-on-caller-thread fallback; intra-phase declared conflict = hard error at tick time |
| Phase 5 worldgen PoC (scalar Perlin oracle + Vector API FMA shim) | ✅ Numbers only; not wired to chunk output |
| Phase 6 block cascade toy (`HeatLevel`, `ConnectedComponentPartitioner`) | ✅ Synthetic; no real `BlockState` |
| Phase 7 PoC benchmark | ✅ 10k entities, 1.43× single-region / 3.50× multi-region; flat hash `af101c41295ec22d` across all configs including §1.6 partition-invariance |

**What does NOT yet exist:**

- Deeper §2 host cleanse: `Level` dissolution, real entity SoA columns from MC, stateless-lighting substrate — still aspirational. Vanilla still does all real work; carved systems shadow it.
- Spatial regions: chunk-ownership assignment, auto-drive, and ownership-based snapshot capture are done; remaining: dynamic split/merge.
- B1 (mergeWithNeighbours): needs MergeSystem + cross-region message bus + oracle test before changes; deferred ~2–3 sessions.
- Mod loader: no discovery, no classloading, no manifest, no packaging. A "mod" is a class compiled into the engine jar.

**Honest bottom line:** Lattice is a deterministic multicore ECS engine with ten live carved subsystems on a real MC server, all hash-identical at 1 and N cores. It is ~38% of the way to a mod loader. The kernel is done, ten subsystems are cleansed (including a live block-write carve), region-owned chunk storage and Position/Velocity authority flip have landed. The remaining hard work is dynamic split/merge, B1 MergeSystem, and the deep Level dissolution.

---

## Architecture (3-layer model)

| Layer | What | Status |
|---|---|---|
| **1. Kernel** | ECS, scheduler, Commit, Region/RegionCoordinator, LatticeRng, WorldStateHasher, DeterminismHarness | ✅ Done |
| **2. Cleansed host** | De-godded `Level` → per-region views, region-owned chunk storage, entity SoA from real MC, stateless-lighting substrate, scheduled-tick queues, immutable registries | 🔄 §2.1–§2.9 complete — ten subsystems carved; block-write path fully exercised; chunk-ownership spatial assignment + auto-drive landed; region-owned chunk storage (`applyBlockWrite`/`beginTick`) landed; Position+Velocity authority flip landed (`seedPositionOnce`/`seedVelocityOnce`); dynamic split/merge + B1 MergeSystem + deep Level dissolution remain |
| **3. Reference mods** | Gravity/movement/AI, lighting logic, worldgen noise kernel + GPU shim | ⚠️ Exist against synthetic stand-ins only |

The engine/mod boundary is **mechanism vs. policy**. §2 cleanses are engine work — only the engine can remove shared mutable state from the host. Game behavior running on top of the contract is a mod.

---

## Critical path to a real mod loader

1. ~~**`view.blocks().blockState(x,y,z)`**~~ ✅ Done — `BlockSource` + `RegionBlockSnapshot`, MC-free in the kernel.
2. ~~**Block writes via `Commit`**~~ ✅ Complete end-to-end — `Commit.setBlock(pos, opaqueId)` stages thread-locally; `PhaseScheduler.drainBlockWrites()` returns them in deterministic `(priority, systemId, pos)` order; `LatticeServer.applyToMC` translates the opaque ID back to a `BlockState` and calls `Level.setBlock`. Kernel stays MC-free (opaque IDs, public `BlockWrite` record). `BlockCopySystem` is a live carved system that reads a marker ICE block's opaque state ID at trigger tick 5 and stages a `Commit.setBlock` write to the target position, exercising the full pipeline against vanilla. All three replayDiff gates PASS 30/30: plain, `-Dlattice.blockWriteCarved=true`, and `-Dlattice.blockWriteCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4`.
3. **Spatial regions** — ✅ chunk-ownership assignment + auto-drive + ownership-based snapshot capture: `LatticeServer.regionForChunk(cx,cz)` (deterministic, whole-chunk) + `repartitionBySpatialChunk()` (migrates entities + components to owning region) + auto-driven from server loop (`-Dlattice.spatialRegions`) + `RegionBlockSnapshot.applyBlockWrite`/`beginTick` for region-owned storage + Position/Velocity authority flip (`seedPositionOnce`/`seedVelocityOnce`). All six replayDiff gates PASS 30/30 including `spatialRegions+regions=4/schedCores=4`. Remaining: dynamic split/merge.
4. **Deeper §2 host cleanse** — region-owned chunk storage, real entity SoA from MC, dissolve `Level` coupling. Hard, high variance (~10–20 sessions).
5. **Phase 7 PoC** — 10k entities, MSPT-vs-core-count + flat-hash-vs-core-count. The flat hash is the thesis.
6. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists.

---

## Building

**Prerequisites:** JDK 26 (system), Gradle wrapper included.

```bash
./gradlew decompile              # download + decompile MC 26.1 (~2 min first run, cached)
./gradlew applyPatches           # extract decompiled sources + apply patches to work/server/
./gradlew build                  # compile Lattice source
./gradlew test                   # run all 168 tests
./gradlew runServer              # run live server (edit run/runServer/eula.txt → eula=true first)
./gradlew replayDiff             # vanilla vs carved oracle (30 ticks, PASS = bit-identical)
./gradlew replayDiff -Dlattice.spatialRegions=true           # spatial auto-drive gate
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4  # N-core gate
./gradlew runBenchmark           # ECS speedup bench (synthetic arena, MSPT vs core count)
./gradlew runWorldgenBenchmark   # worldgen noise throughput bench
./gradlew rebuildPatches         # regenerate patches/server/*.patch from work/server git log
```

---

## Key invariants (do not weaken without surfacing the tradeoff)

- **Determinism = core-count-invariant on a fixed binary.** Same seed + inputs → identical world state regardless of thread count or dispatch order.
- **`StrictMath` (not `Math`) on the tick path.** Vector API and GPU are forbidden in the deterministic tick path — legal only in fenced off-tick zones.
- **`BlockSource` stays MC-free** (`ecs/` package). Never put `BlockState` through `View` — it breaks unit tests that run without MC bootstrap.
- **`vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.** GlobalTickThread guarantee.
- **Unresolved intra-phase conflicts are a build error.** Shipping an ambiguity violates the contract.
- **RNG:** no shared cursor. Each system gets `(worldSeed, entityId, tick, systemId)` keyed splittable stream.

---

## Patches model

`patches/server/` contains git-format patches applied over the decompiled vanilla server in `work/server/`. Only build tooling, patches, and Lattice source are committed here. Decompiled MC source is generated locally and never committed.

---

## Legal

This repository contains only build tooling, patch files, and Lattice's own source. Decompiled Minecraft source is generated locally by downloading the official server jar from Mojang and is never committed.
