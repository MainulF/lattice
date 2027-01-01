# Lattice

A multicore server mod loader for Minecraft Java 26.1. Lattice mods declare their data
access so the engine can schedule work across CPU cores and commit results in order.

[Download 0.1.0](https://github.com/MainulF/lattice/releases/tag/v0.1.0) · [Build and run](RELEASE.md) · [Kotlin modding](KOTLIN_MODDING.md) · [LGPL-3.0-or-later](LICENSE)

This project is independent of Mojang and Microsoft. The license covers original Lattice
code. Minecraft and third-party materials retain their respective licenses.

## What it is

The thesis: **A + B + C + D simultaneously**, where no prior system takes all four.

- **A** — spatial parallelism (Folia-style region ownership)
- **B** — system parallelism (Bevy-style declared access contract)
- **C** — off-tick parallelism (C2ME-style fenced generation/IO)
- **D** — determinism — core-count-and-schedule-invariant. Same seed + inputs → identical world state at any thread count, always.

The mechanism: a **compute/commit phase split**. Every system is a pure function `(frozen snapshot, derived RNG) → write_set`. Systems read the same pre-phase snapshot; writes stage thread-locally and commit in a deterministic total order `(phase, priority, region, entity, component)`. Data races are unrepresentable by construction, not merely unobserved.

See [`lattice-design.md`](lattice-design.md) for the full architecture.

---

## Dedicated server status

Lattice runs Minecraft Java 26.1 with server-side Java and Kotlin mods. Connect with a vanilla
26.1 client. The client loader and content API are still planned. The release passed 246
unit tests, all 49 checks in the replay and benchmark suite, and a 30-tick packaged server
smoke test with the example mod.

| Area | State |
|---|---|
| ECS kernel (`PhaseScheduler`, `Commit`, `RegionCoordinator`, `LatticeRng`, `DeterminismHarness`) | ✅ |
| Live server replay checks | ✅ Fixtures compare hashes against vanilla for item mechanics, block writes, falling blocks, fluids, scheduled block ticks and block events. Item carves ship disabled. The roof and wall fixtures exercise the movement fallback. |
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

**Prerequisites** include JDK 26, Git and Bash. Use the included Gradle wrapper.

On a fresh checkout run `./gradlew applyPatches` followed by `scripts/check-server.sh`.
The first command recreates `work/server`, so save any local patch edits first. The second
builds and tests the server, compiles the example against an isolated local Maven repository
and checks the launcher with `--help`. It leaves the Minecraft EULA decision to the operator.
Keep the assembled server local because it contains Minecraft binaries.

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
./gradlew test                     # 246 unit tests
```

**The oracle.** `replayDiff` runs the server twice — pure vanilla, then with Lattice's carved
systems — and compares a world-state hash every tick. `PASS — 30/30 ticks` means bit-identical.

```bash
./gradlew replayDiff                                              # baseline, 1 region
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4   # 4 regions on 4 cores
scripts/rd.sh -Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true -- fired
                                          # one gate + grep the carved server log for a pattern
scripts/gates.sh                          # unit tests, replay checks, negative controls and live benchmarks
```

Tick-limited server runs use temporary loopback-only worlds in `build/fixture-servers`.
They reuse the existing EULA decision from `run/runServer/eula.txt`, leave development
worlds untouched, and remove successful fixtures. Failed fixtures remain for diagnosis.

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
again, and connect a vanilla 26.1 client to `localhost`.

> **Live mode.** On a normal server the Lattice pipeline runs inside the overworld entity tick
> (no `lattice.tickLimit` needed): the carve flags hand overworld item entities to the ECS and the
> results are written back to the real entities. Other entity types run vanilla code, with mod systems layered on top (below).
> Gate: `./gradlew replayDiff -Dlattice.liveScenario=true` (live tick path, bit-identical to vanilla).
> Item carves remain experimental and disabled by default. In live mode, movement falls back
> to vanilla beneath roofs, across changes in surface height or outside the captured area.
> Flat columns alone cannot identify every collision shape. Fire and health can also overwrite
> vanilla damage. Run `./gradlew replayDiff -Dlattice.liveScenario=true -Dlattice.terrainScenario=true`
> to check the roof and wall cases.

**Entities.** When a mod registers a system, every entity the overworld ticks is mirrored into the
ECS each tick with `EntityKind` (`type()` = `"minecraft:zombie"` etc., `is(EntityKind.LIVING|MOB|
MONSTER|PLAYER|ITEM)`), `Position`, `Velocity` and `Health`. Systems run in parallel across
regions; writes to those components are applied back to the real entity after the step (never to
players). Vanilla AI still runs; your systems layer on top. Example: `src/testmod/.../herd/`.

**Run a real server (no Gradle).** `./gradlew dist` builds `build/dist/lattice-server/`:
`start.sh`, `lattice.properties` (parallelism, which mechanics Lattice owns, mods directory),
`mods/`, and `lib/` + `patches/` (Minecraft, its libraries, Lattice). Copy the directory anywhere,
run `./start.sh` once, set `eula=true` in `eula.txt`, run it again, connect a 26.1 client.
Re-running `dist` refreshes only `lib/` and `patches/`. `lib/` holds the Minecraft server jar: keep
the directory for your own use, don't redistribute it.

**Mod dev kit.** `./gradlew publishToMavenLocal` installs `io.github.mainulf.lattice:lattice-api:0.1.0`
into `~/.m2`. `examples/regen-mod/` is a standalone mod project using it (`cd examples/regen-mod &&
../../gradlew build` → `build/libs/regen-mod.jar`; drop it into the server's `mods/`). Copy that
directory to start your own mod.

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

**Commands and hooks.** `ctx.registerCommand("name", permissionLevel, inv -> { inv.reply("…"); return 1; })`
adds `/name [args…]`; `ctx.onServerStarted`, `onServerStopping` and `onTickEnd` take a
`ServerInfo` (tick, regions, cores, entity count, last step time). These run on the main thread,
not in the parallel step. `/lattice` shows the engine's status.

Compile against this project's classes, drop the jar in a directory and start with
`-Dlattice.modsDir=/abs/path/to/dir`. Systems read a frozen snapshot and write only through
`commit`; declare every component you touch in `Access` (two systems in one phase writing the same
thing is a startup error). Use `StrictMath`/`lattice.math.*`, never `Math`/`kotlin.math`, and the
`View`'s RNG, never your own. Working examples: `src/testmod/` (`./gradlew windModJar
driftModJar` builds them into `build/testmods/`); Kotlin specifics in `KOTLIN_MODDING.md`; the
contract in `lattice-design.md` §3.

---

## Performance

`./gradlew liveBench` runs the real server tick loop on a flat world with 2000 cows/sheep (vanilla
AI on), the item carves, and the `swarm` test mod (a per-mob steering system scoring 256 headings),
once per core count, and fails unless every run produces the same world hash every tick.
Ryzen 7 5700G (8 cores / 16 threads), 240 measured ticks after a 60-tick warm-up, ms per tick:

| `schedCores` | MSPT | Lattice (sync + step + write-back) | parallel step |
|---|---|---|---|
| 1 | 46.5 | 25.1 | 23.6 |
| 2 | 36.0 | 14.1 | 12.7 |
| 4 | 31.8 | 9.4 | 8.0 |
| 8 | 31.2 | 8.2 | 6.8 |

Work that runs as Lattice systems (engine-owned mechanics and mod systems) scales across cores:
here the server goes from 46.5 ms (under 20 TPS) to 31 ms. The table above predates parallel
vanilla mob movement (below), so vanilla mob AI was still serial in it.

### Parallel vanilla (on by default: `parallelMobs=true`)

Vanilla mob movement (travel/collision), block effects and push-neighbour lookups run on all
cores; side effects are replayed in tick order, so the world is identical at any core count (not
bit-identical to single-threaded vanilla — see DECISIONS s65). Same fixture, **no mods**, 300
ticks, ms per tick on a Ryzen 7 5700G (8 cores / 16 threads); "vanilla" is the Lattice build with
every feature off (`-PbenchVanilla`: no carves, parallel mobs off; the engine hook costs ~0.1 ms):

| fixture | vanilla | 1 core | 4 cores | 8 cores | 16 threads |
|---|---|---|---|---|---|
| flat grass, 2000 cows/sheep | 22.2 | 25.3 | 13.2 | 12.0 | **10.8** (2.05×) |
| varied (`-Dlattice.benchVaried`: drops, water, lava, ladders, slime, ...) | 28.8 | 28.4 | 19.5 | 18.5 | **17.9** (1.61×) |
| mixed (`-Dlattice.benchMixed`: 30 mob types incl. villagers, riders) | 43.4 | 45.0 | 36.1 | 34.7 | **34.8** (1.25×) |

Speedup is largest where movement dominates. On the mixed fixture most of the tick is mob AI
(brains, goals, pathfinding), which is still serial; on one core the pass split costs up to ~3 ms.
Reproduce: `./gradlew liveBench -PbenchNoMods -PbenchCores=1,4,8,16 -PbenchTicks=300
-Dlattice.parallelMobs=true -Dlattice.hashMobs=true [-Dlattice.benchVaried=true | -Dlattice.benchMixed=true]`,
and the baseline with `-PbenchVanilla -PbenchCores=1` and no `parallelMobs`. Other options:
`-Dlattice.benchMobs=2000 -Dlattice.swarmSamples=256 -Dlattice.benchNoAi=true`; logs in
`build/liveBench/` (`run-<i>.log` per run).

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
