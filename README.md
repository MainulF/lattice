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

## Status (2026-10-02)

The kernel, the cleansed-host carves and the mod loader are done; every item on the current
roadmap is closed or argued out of scope (see `HANDOFF.md`, `DECISIONS.md`). a 32-gate matrix passes (236 unit tests + 31 live
replayDiff gates).

| Area | State |
|---|---|
| ECS kernel (`PhaseScheduler`, `Commit`, `RegionCoordinator`, `LatticeRng`, `DeterminismHarness`) | ✅ |
| Live carves on a real MC 26.1 server, bit-identical to vanilla at 1 and N cores | ✅ item movement/lifetime/fire/damage/merge, block writes, falling blocks, fluids, block scheduled ticks + block events, frozen game rules |
| Lighting (§2.4) | ✅ proven unaffected by region scheduling (`-Dlattice.hashLight` gate); propagation stays vanilla (mod policy) |
| §1.6 spatial regions | ✅ one chunk→region authority (`ChunkOwnership`); density-driven split/merge moves chunks, and their entities + queued state follow |
| §3 mod loader | ✅ jar discovery (`lattice.mod.properties`), deterministic init order, shared class loader, startup validation, event bus, block-update partition hook |
| Worldgen noise kernel / GPU shim, cascade toy | ⚠️ PoC against synthetic stand-ins (Layer 3 reference mods) |

**Deferred until something needs them** (DECISIONS 62c/63b/63c): an end-of-tick light settle
barrier (once a carved mechanic reads light), vanilla's merge section-walk order (with the item
policy port), engine-published decision events and a live mod-partitioner gate.

---

## Architecture (3-layer model)

| Layer | What | Status |
|---|---|---|
| **1. Kernel** | ECS, scheduler, Commit, Region/RegionCoordinator, LatticeRng, WorldStateHasher, DeterminismHarness | ✅ Done |
| **2. Cleansed host** | De-godded `Level` → per-region views, region-owned chunk storage, entity SoA from real MC, stateless-lighting substrate, scheduled-tick queues, immutable registries | 🔄 §2.1–§2.9 + B1 complete — eleven subsystems carved; block-write path fully exercised; chunk-ownership spatial assignment + auto-drive + dynamic split/merge landed; region-owned chunk storage (`applyBlockWrite`/`beginTick`) landed; Position+Velocity authority flip landed (`seedPositionOnce`/`seedVelocityOnce`); deep Level dissolution remains |
| **3. Reference mods** | Gravity/movement/AI, lighting logic, worldgen noise kernel + GPU shim | ⚠️ Exist against synthetic stand-ins only |

The engine/mod boundary is **mechanism vs. policy**. §2 cleanses are engine work — only the engine can remove shared mutable state from the host. Game behavior running on top of the contract is a mod.

---

## Roadmap

The original critical path — block reads/writes through the kernel, spatial regions, the §2 host
cleanse, the Phase 7 PoC benchmark, and the mod loader — is complete. Per-step history and every
pinned choice live in `DECISIONS.md`; the current state and next step in `HANDOFF.md`.

---

## Building

**Prerequisites:** JDK 26 (system), Gradle wrapper included.

```bash
./gradlew decompile              # download + decompile MC 26.1 (~2 min first run, cached)
./gradlew applyPatches           # extract decompiled sources + apply patches to work/server/
./gradlew build                  # compile Lattice source
./gradlew test                   # run all unit tests (~10s)
./gradlew runServer              # run live server (edit run/runServer/eula.txt → eula=true first)
./gradlew replayDiff             # vanilla vs carved oracle (30 ticks, PASS = bit-identical)
./gradlew replayDiff -Dlattice.spatialRegions=true           # spatial auto-drive gate
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4  # N-core gate
./gradlew runBenchmark           # ECS speedup bench (synthetic arena, MSPT vs core count)
./gradlew runPocBenchmark        # §5 PoC sweep — MSPT + hash vs core count, partition-invariance
./gradlew runPocBenchmark -Dlattice.pocCoreCounts=1,2,3,4,6,8,12,16 \
  -Dlattice.pocRegions=4 -Dlattice.pocMultiRegionConfigs=1:1,4:1,1:4,4:2,2:4  # reproducible wider sweep
./gradlew runWorldgenBenchmark   # worldgen noise throughput bench
./gradlew rebuildPatches         # regenerate patches/server/*.patch from work/server git log
```

---

## Testing it yourself

**One-time setup.** Install JDK 26. If it isn't in a standard location, tell Gradle where it is in
`~/.gradle/gradle.properties` (`org.gradle.java.installations.paths=/path/to/jdk-26`). Then:

```bash
./gradlew decompile applyPatches   # fetch + decompile MC 26.1, apply patches (~2 min, once)
./gradlew test                     # 236 unit tests, ~10s
```

**The oracle.** `replayDiff` runs the server twice — pure vanilla, then with Lattice's carved
systems — and compares a world-state hash every tick. `PASS — 30/30 ticks` means bit-identical.

```bash
./gradlew replayDiff                                              # baseline, 1 region
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4   # 4 regions on 4 cores
scripts/rd.sh -Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true -- fired
                                          # one gate + grep the carved server log for a pattern
scripts/gates.sh                          # everything: unit tests + 31 gates, ~15 min
```

Logs land in `build/replayDiff/{vanilla,carved}.log`. The vanilla run is cached by build
content; add `-PreplayDiffFresh` to force it. Don't edit sources while `gates.sh` runs (each
gate recompiles).

**Prove the oracle bites.** Break something on purpose and watch it fail: in
`LiveMovementSystem`, change `onGround ? -0.0 :` to `onGround ? 0.0 :` (vanilla produces a
negative zero there), then `./gradlew replayDiff` → `FAIL — hash sequences differ`. Revert.
(Gravity/friction tweaks pass the default run: its items rest on the ground, where neither applies —
use a moving fixture such as `-Dlattice.fallingBlockScenario=true` for those.)

**Flags** (`-Dlattice.*`, forwarded to `runServer` and the carved replay run):

| Flag | Effect |
|---|---|
| `regions=N`, `schedCores=N` | region count / scheduler threads |
| `spatialRegions` | regions own chunks; entities follow their chunk |
| `dynamicSplitMerge` | density-driven region split/merge (with `spatialRegions`: moves chunks) |
| `mergeCarved`, `fallingBlockCarved`, `fluidCarved`, `blockTicksCarved`, `blockEventsCarved`, `blockWriteCarved` | hand that mechanic to Lattice instead of vanilla |
| `modsDir=/abs/path` | load mod jars from a directory |
| `checkOwnership` | assert the §1.6 ownership invariant every repartition (debug) |
| `*Scenario`, `hashBlocks`, `hashLight` | oracle fixtures / extra hash coverage (testing only) |

## Using it

**Run a server.** `./gradlew runServer` once, set `eula=true` in `run/runServer/eula.txt`, run it
again, and connect a vanilla 26.1 client to `localhost`. Add carve and region flags to run the
game on Lattice, e.g.

```bash
./gradlew runServer -Dlattice.regions=4 -Dlattice.schedCores=4 -Dlattice.spatialRegions=true \
  -Dlattice.mergeCarved=true -Dlattice.fallingBlockCarved=true -Dlattice.fluidCarved=true
```

Leave the `*Scenario` flags off for play — they build test fixtures in the world.

**Write a mod.** A mod is a jar with a `lattice.mod.properties` at its root:

```properties
id=mymod
version=1.0.0
entrypoint=com.example.MyMod
depends=wind          # optional, comma-separated mod ids
```

The entrypoint implements `LatticeMod` and registers systems in `init`:

```java
public final class MyMod implements LatticeMod {
    @Override public void init(ModContext ctx) {
        ctx.registerSystem("push", () -> (view, commit) -> {
            for (long e : view.query(Position.class)) {
                Position p = view.get(e, Position.class);
                commit.set(e, new Position(p.x(), p.y(), p.z() + 0.01));
            }
        }, Access.builder().reads(Position.class).writes(Position.class).build(), Phase.MOVEMENT, 0);
    }
}
```

Compile against this project's classes, drop the jar in a directory and start with
`-Dlattice.modsDir=/abs/path/to/dir`. Systems read a frozen snapshot and write only through
`commit`; declare every component you touch in `Access` (two systems in one phase writing the same
thing is a startup error). Use `StrictMath`/`lattice.math.*`, never `Math`/`kotlin.math`, and the
`View`'s RNG, never your own. Working examples: `src/testmod/` (`./gradlew windModJar
driftModJar` builds them into `build/testmods/`); Kotlin specifics in `KOTLIN_MODDING.md`; the
contract in `lattice-design.md` §3.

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
