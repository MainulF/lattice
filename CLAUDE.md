# CLAUDE.md

Guidance for Claude Code working in this repository.

## Session start — do this first, nothing else

1. Read `HANDOFF.md` — it has the last known green state and the next step.
2. Check `git diff --stat HEAD src/` — if no source changes since last commit, **do not rerun tests**. Trust HANDOFF.md's stated test count. Tests are slow (~10s) and burning tokens to re-confirm a green state that hasn't changed is waste.
3. If source files have changed (you wrote code this session), run `./gradlew test` before committing.
4. Never run `./gradlew test --rerun-tasks` at session start. Only use `--rerun-tasks` when you genuinely need the count (e.g. updating docs with a new total).

## Build commands

```bash
./gradlew decompile              # download + decompile MC 26.1 (~2 min first run, cached)
./gradlew applyPatches           # extract decompiled sources + apply patches to work/server/
./gradlew rebuildPatches         # regenerate patches/server/*.patch from work/server git log
./gradlew build                  # compile Lattice source (src/)
./gradlew test                   # run all tests
./gradlew runServer              # run live MC server (run/runServer/ is working dir)
./gradlew replayDiff             # §10.5 oracle: vanilla vs carved, 30 ticks, assert bit-identical
./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4  # N-core gate
./gradlew runBenchmark           # ECS speedup bench
./gradlew runWorldgenBenchmark   # worldgen noise throughput bench
```

First `runServer`: VanillaGradle creates `run/runServer/eula.txt` — edit to `eula=true` before re-running. `run/` is gitignored.

## The authoritative spec

`lattice-design.md` is the authoritative design. On any conflict between this file and the design doc, **the design doc wins**.

## The load-bearing constraint: determinism (§1)

- **Core-count-and-schedule-invariant on a fixed binary.** Same seed + inputs → identical world state regardless of thread count or dispatch order.
- **Compute/commit phase split:** every system is `(frozen snapshot, derived RNG) → write_set`. Systems read the same pre-phase snapshot; writes stage thread-locally; commit applies in deterministic order `(phase, priority, region, entity, component)`.
- **`StrictMath` (not `Math`) on the tick path.** Vector API and GPU are forbidden in the deterministic tick path — legal only in fenced off-tick zones (§4).
- **RNG:** no shared cursor. Each system gets `(worldSeed, entityId, tick, systemId)` keyed splittable stream.
- **Region split/merge (§1.6) — the hardest invariant:** boundaries may change scheduling but must never change results. Cross-region == intra-region behavior.
- **Unresolved intra-phase conflicts are a build error** (§3.4). Never ship an ambiguity.

## Key invariants to never break

- **`BlockSource` stays MC-free** (`ecs/` package). Never put `BlockState` through `View` — it breaks unit tests that run without MC bootstrap.
- **`vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.** GlobalTickThread guarantee.
- **`blockSnapshots[i]` wired to `schedulers[i]` once at construction.** Same instance reused tick-to-tick (clear+capture cycles data in-place). `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- **`actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.** Using `vy` would skip setPos on landing.
- **`vy = onGround ? -0.0 : vy * FRICTION_Y`.** IEEE-754 signed zero must match vanilla.
- **Oracle items must stay within a chunk that is actually loaded to `FullChunkStatus.FULL`.** By default only chunk 0 (x=0..15) is loaded. `-Dlattice.multiChunkScenario` additionally loads chunk (0,1) (z=16..31) via the same synchronous `addTicketWithRadius`+`getChunk(...,FULL,true)` pattern — verify FULL via `latticeVisibleChunkKeys()`, don't assume a ticket alone guarantees it (a wider ticket radius loads an outer ring at sub-FULL status, which silently drops from capture per the item-4 FULL-filter invariant below).

## Subsystem cleanse method (§2)

**Don't make structures thread-safe; remove the shared mutable state.** Single-owner, not locks. The §2 cleanses are engine work — only the engine can remove shared mutable state from the host. Game behavior on top of the contract is a mod.

The engine/mod boundary is **mechanism vs. policy**:
- Mechanism (engine): ECS, scheduler, Commit, Region/RegionCoordinator, block snapshot infrastructure, GlobalTickThread, immutable registries, cross-region message bus.
- Policy (mod): gravity/movement/AI, lighting propagation, redstone, worldgen noise kernel + GPU shim.

## The 4b.0 method — always write the oracle test first

Before any mechanism, write a test that fails for the right reason. The mechanism is correct only when it makes that test pass. Never write split/cleanse/refactor machinery before the discriminating test exists.

## Patches (work/server/)

The `work/server/` git tree is the applied + committed state. When modifying `work/server/` files:
1. Make changes in `work/server/`
2. `git add` + `git commit` within `work/server/`
3. `./gradlew rebuildPatches` from the project root to regenerate `patches/server/*.patch`
4. Stage and commit the new/updated patch files in the main repo

## Working norms

- The `DeterminismHarness` is the gate at every milestone. Any divergence = contract violation, not flakiness.
- Java on the engine tick path. Kotlin for the mod-facing API (§3). Do not rewrite engine types in Kotlin.
- `@JvmField` on companion `ACCESS` is mandatory for the scheduler's reflection path.
- `kotlin.math.*` is forbidden on the tick path — use `lattice.math.*` (StrictMath wrappers).
- Implementation language: Java; JDK 26 (system). Kotlin 2.2.0 pinned (update to 2.4.0 when it ships on Maven Central).
