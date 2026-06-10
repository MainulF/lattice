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

## Honest status (2026-06-10)

**What exists and works:**

| Layer | State |
|---|---|
| ECS kernel (`PhaseScheduler`, `Commit`, `RegionCoordinator`, `LatticeRng`, `WorldStateHasher`, `DeterminismHarness`) | ✅ Real, solid, 155 tests green |
| Java + Kotlin mod authoring API (`Component`, `Access` DSL, `View`, reified extensions, `lattice.math.*`) | ✅ Cross-language hash equivalence gated |
| Live server seam (`LatticeServer`, `replayDiff` oracle) | ✅ Nine item-entity subsystems carved (§2.1–§2.9): movement/friction, lifetime, pickup delay, fluid movement, fire ticks, fire/lava/explosion/cactus damage, void kill — all PASS 30/30 at 1-core and 4-regions/4-schedCores |
| Per-region frozen block snapshots (`RegionBlockSnapshot`, `BlockSource`) | ✅ Each region captures only its entities' chunks; `BlockSource` interface is MC-free in the kernel |
| §3.3/§3.4 scheduler enforcement | ✅ `Access.OPAQUE` → serial-on-caller-thread fallback; intra-phase declared conflict = hard error at tick time |
| Phase 5 worldgen PoC (scalar Perlin oracle + Vector API FMA shim) | ✅ Numbers only; not wired to chunk output |
| Phase 6 block cascade toy (`HeatLevel`, `ConnectedComponentPartitioner`) | ✅ Synthetic; no real `BlockState` |

**What does NOT yet exist:**

- Deeper §2 host cleanse: `Level` dissolution, region-owned chunk storage (`PalettedContainer` per region), real entity SoA columns from MC, stateless-lighting substrate — still aspirational. Vanilla still does all real work; carved systems shadow it.
- Spatial regions: chunk-ownership assignment and auto-drive are done; remaining: ownership-based snapshot capture (regions capture ALL owned loaded chunks, not just entity-occupied ones), and dynamic split/merge on top.
- Mod loader: no discovery, no classloading, no manifest, no packaging. A "mod" is a class compiled into the engine jar.
- A block-writing *carve*: the `Commit.setBlock` → `Level.setBlock` write path exists and is unit-tested, but no carved game behavior places blocks through it yet (a replayDiff block-write scenario is future work).
- Phase 7 PoC workload (10k entities, MSPT curves proving the thesis on real MC).

**Honest bottom line:** Lattice is a deterministic multicore ECS engine with nine live carved subsystems on a real MC server, all hash-identical at 1 and N cores. It is ~35% of the way to a mod loader. The kernel is done, nine subsystems are cleansed, block-write path wired, spatial regions auto-driven. The deeper host cleanse (`Level` dissolution, region-owned chunk storage) is the remaining hard work.

---

## Architecture (3-layer model)

| Layer | What | Status |
|---|---|---|
| **1. Kernel** | ECS, scheduler, Commit, Region/RegionCoordinator, LatticeRng, WorldStateHasher, DeterminismHarness | ✅ Done |
| **2. Cleansed host** | De-godded `Level` → per-region views, region-owned chunk storage, entity SoA from real MC, stateless-lighting substrate, scheduled-tick queues, immutable registries | 🔄 §2.1–§2.9 complete — nine subsystems carved (block reads, movement, lifetime, fire, health, explosion, cactus/void); block-write path (`Commit.setBlock` → `Level.setBlock`) wired + unit-tested; chunk-ownership spatial assignment (`regionForChunk`/`repartitionBySpatialChunk`) landed + auto-driven from server loop (`-Dlattice.spatialRegions`); dynamic split/merge remain |
| **3. Reference mods** | Gravity/movement/AI, lighting logic, worldgen noise kernel + GPU shim | ⚠️ Exist against synthetic stand-ins only |

The engine/mod boundary is **mechanism vs. policy**. §2 cleanses are engine work — only the engine can remove shared mutable state from the host. Game behavior running on top of the contract is a mod.

---

## Critical path to a real mod loader

1. ~~**`view.blocks().blockState(x,y,z)`**~~ ✅ Done — `BlockSource` + `RegionBlockSnapshot`, MC-free in the kernel.
2. ~~**Block writes via `Commit`**~~ ✅ Mechanism done — `Commit.setBlock(pos, opaqueId)` stages thread-locally; `PhaseScheduler.drainBlockWrites()` returns them in deterministic `(priority, systemId, pos)` order; `LatticeServer.applyToMC` translates the opaque ID back to a `BlockState` and calls `Level.setBlock`. Kernel stays MC-free (opaque IDs, public `BlockWrite` record). A carved scenario through this path is future work.
3. **Spatial regions** — ✅ chunk-ownership assignment + auto-drive: `LatticeServer.regionForChunk(cx,cz)` (deterministic, whole-chunk) + `repartitionBySpatialChunk()` (migrates entities + components to owning region, via proven `repartitionByPosition` path) + auto-driven from server loop (`-Dlattice.spatialRegions`, after `applyToMC` before next `syncFromMC`) + a replayDiff spatial gate (`./gradlew replayDiff -Dlattice.spatialRegions=true`). Remaining: dynamic split/merge; ownership-based snapshot capture (regions capture all owned chunks, not just entity-occupied ones).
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
./gradlew test                   # run all 155 tests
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
