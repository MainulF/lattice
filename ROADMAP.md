# ROADMAP — Lattice

**Written:** 2026-06-02 (session 10, updated session 10 end)**
**Anchors:** `lattice-design.md` (authoritative spec), `HANDOFF.md` (state), `DECISIONS.md` (pinned choices).
On any conflict, the design doc wins. This file is the *forward plan*; it does not restate §5, it sequences it.

---

## 0. Where we are (entry state)

| Phase | Status |
|---|---|
| 0 — Host prep | ✅ complete |
| 1 — Serial correctness skeleton | ✅ complete (100-tick replay-diff bit-identical) |
| 2 — Determinism harness + RNG/registry cleanse | ✅ complete |
| 3 — Intra-region parallelism (axis B) | ✅ PoC complete (entity-range splitting, flat hash) |
| 4 — Inter-region parallelism (axis A) | ⚠️ **PoC exit met** (4a+4c+4e); 4b/GlobalTickThread remain; 4d ✅ complete |
| S — Live server integration | ✅ **S-complete** (session 16+22): close() wired; live gate green (4 regions / 4 schedCores / 100 ticks bit-identical). GlobalTickThread ✅ complete (session 22). |
| 5 — Native worldgen | ⚠️ **PoC + bench complete** (sessions 23–24): OffTickContext seam + PerlinNoise oracle + VectorNoiseKernel + NoiseKernelProvider + WorldgenBenchmark; 7 tests green. Throughput bench: scalar ~45 Msamples/s; FMA-only shim ~33–35 Msamples/s (slower — perm lookups dominate; native downcalls needed for real speedup) |
| 6 — Block cascade + redstone hook | ⚠️ **Oracle phase** (session 25): firing-order + message-pipeline oracles green; cascade machinery not yet built |

**94 tests green, 0 skipped** (session 25). `DeterminismHarnessTest` 23, `EcsTest` 12, `RegionCoordinatorTest` 18, `LatticeServerTest` 15, `KotlinInteropTest` 2, `KtMovementSystemTest` 4, `KtExampleModTest` 3, `KtLightingSystemTest` 3, `DemoMovementSystemTest` 4, `WorldgenNoiseTest` 7, `BlockCascadeTest` 3.
Peak measured speedup **3.85×** at (A=4, B=2), flat world-state hash across all configs — the thesis is demonstrated for the PoC.

**The new directive (2026-06-02):** Kotlin becomes the **primary mod-development language**; Java stays fully supported. See Milestone K and `DECISIONS.md` 2026-06-02.
**Kotlin status: on standby.** Kotlin work is deferred until engine milestones stabilize. Do not drop the project bytecode target or add the Kotlin plugin until Milestone K is activated. See §2.

### Engine boundary — mechanism vs policy (the 3-layer model) *(pinned 2026-06-02, session 16)*

The engine/mod line is **mechanism vs. policy**, not API-vs-implementation. A mod cannot own a
thread-safety contract — that is a property of the shared substrate, and §2's method is "remove
shared mutable state *from the host*." So the §2 cleanses are engine work even though they are not
"pure API." Full rationale: `DECISIONS.md` 2026-06-02 "Engine boundary: mechanism-vs-policy".

| Layer | What | Where |
|---|---|---|
| **1. Kernel** (pure mechanism) | ECS, `PhaseScheduler`, `Commit`, `Region`/`RegionCoordinator`, `LatticeRng`, `WorldStateHasher`, `DeterminismHarness` | engine |
| **2. Cleansed host** (host made thread-safe, §2) | de-godded `Level`→per-region views, region-owned chunk storage, entity SoA columns, stateless-lighting *substrate*, scheduled-tick queues, `GlobalTickThread`, immutable registries, cross-region message bus, FFM off-tick hook, `LatticeServer` seam | engine |
| **3. Reference mods** (policy) | gravity/movement/collision/AI, lighting *propagation logic*, redstone, worldgen noise kernel + GPU shim | mod |

**Reclassification (vs. the earlier "API only" framing):** chunk **ownership / region assignment /
split-merge mechanism** = engine (axis-A infra). Chunk **content / worldgen / GPU** = mod. The
split-merge **trigger policy** (density thresholds, *when* to split) = a mod-facing hook, like the
§2.5 redstone partition hook. This supersedes the imprecise "chunk management → mod" note.

---

## 1. The one architectural decision this plan adds

**The deterministic engine stays Java. Only the mod-facing API (§3) becomes Kotlin-first.**

There are two layers, and only one moves:

- **Engine (Java, untouched):** `PhaseScheduler`, `ComponentStore`/`ComponentColumn`, `Commit`/`CommitBuffer`, `RegionCoordinator`/`Region`, `LatticeRng`, `WorldStateHasher`. This is the hot deterministic tick path, already audited for `strictfp` + `StrictMath` (§1.5). Rewriting it in Kotlin would be reckless churn against a contract that is green. **Do not touch it.**
- **Mod-facing API (§3, becomes Kotlin-first):** `Component`, `LatticeSystem`, `Access`, `View`, `Commit`, `Phase`, `@SystemDef`. A Kotlin front-end wraps these *same* Java types — idiomatic for Kotlin authors, compiling down to exactly the types the scheduler already reads. Java mods keep using the Java types directly.

"Kotlin as primary mod language" = **a Kotlin front-end over the same §3 model — not a rewrite, not a contract change.** This is consistent with "design doc wins": we are adding a front-end, not contradicting §3. The §3 code examples may later be re-illustrated in Kotlin (cosmetic).

**Toolchain status (resolved, no bytecode drop needed):** Kotlin 2.4.0-RC2 (2026) explicitly added `jvmTarget 26` support — the compiler can now generate Java 26 bytecode. When 2.4.0 ships stable, pin it and the engine's existing bytecode target requires no change. **Do not drop `--release` to 25.** The `DECISIONS.md` 2026-06-02 entry's `--release 25` plan is superseded by this; the rest of that entry (engine stays Java, mod-facing API goes Kotlin-first, determinism rules) stands unchanged.

---

## 2. Milestone K — Kotlin mod-development API  ✅ COMPLETE *(session 14, 2026-06-02)*

**Status: K1 done (session 14, 2026-06-02).** Kotlin 2.2.0 is pinned (Kotlin 2.4.0 is not yet on Maven Central; update pin when it ships). jvmTarget=24 (Kotlin 2.2.0 max; see `gradle.properties` comment). Engine Java stays at 26. 57 tests green.

**When Kotlin 2.4.0 ships:** update `kotlin("jvm") version "..."` in `build.gradle.kts`, set `jvmTarget.set(JvmTarget.JVM_26)`, and remove `kotlin.jvm.target.validation.mode=warning` from `gradle.properties`.

### K1 — Toolchain + build ✅ *(session 14)*
1. ✅ Added `kotlin("jvm") version "2.2.0"` plugin, set `jvmTarget = JVM_24` (Kotlin 2.2.0 max). **No `--release` change on engine.**
2. ✅ **Interop proof:** `KotlinInteropTest` — Kotlin `data class` as `Component`, Kotlin lambda as `LatticeSystem`, `Access.builder()` via `::class.java`. Compiles and runs.
3. Layout deferred to K2: Kotlin source currently in `src/test/kotlin` (proof only); K2 adds the actual API surface to `src/main/kotlin` or a dedicated source set.

**Exit:** Kotlin 2.2.0 compiles against the engine at existing bytecode target; 55 prior Java tests still green + 2 new Kotlin interop tests = 57 total.

### K2 — Idiomatic Kotlin API surface ✅ *(session 14)*
- ✅ Reified extensions: `view.get<Position>(id)`, `view.query<Position, Velocity>()`, `commit.remove<C>(entity)` — in `ext/LatticeExt.kt`. Note: two `query()` overloads require `@JvmName` to avoid identical JVM signatures after type erasure.
- ✅ **Access DSL:** `access { reads<Position>(); reads<Velocity>(); writes<Position>(); writes<Velocity>() }` building the identical `Access` object the Java builder produces.
- ✅ System authoring: `@SystemDef` annotation + `@JvmField val ACCESS` in companion object (critical: without `@JvmField`, `cls.getField("ACCESS")` throws `NoSuchFieldException` and falls back to `Access.OPAQUE`, making the hash gate vacuous).
- ✅ **`lattice.math`** — `StrictMath` wrappers as top-level Kotlin functions (`sin`, `cos`, `exp`, …) in `math/LatticeMath.kt`. Not exercised by MovementSystem twin (no transcendentals), shipped as API. A Physics+Wander twin would verify them.
- ✅ `FRICTION_XZ_D = 0.98f.toDouble()` pattern documented — required to replicate Java's float→double widening in Kotlin where mixed `Double * Float` is a type error.

**K2 gate tests (all green):**
- ✅ `ktMovementSystem_accessIsNonOpaque()` — guards against OPAQUE fallback trap; hash alone cannot catch this.
- ✅ `ktMovementSystem_flatHashAcrossCoreCounts()` — harness at `.at(1).at(2).at(4)`, flat.
- ✅ `ktMovementSystem_hashIdenticalToJavaTwin()` — 50-tick log, bit-for-bit identical to Java `MovementSystem`.

### K3 — Porting guide + example Kotlin mod ✅ *(session 14)*
- ✅ `KtPhysicsWanderSystem` in `src/main/kotlin/.../examplemod/`: gravity + per-entity wander AI using `lattice.math.cos/sin` (StrictMath wrappers) + `view.rng().forEntity(id)`. Full K2 API surface exercised, including the `lattice.math` wrappers that `MovementSystem` alone cannot test.
- ✅ `KOTLIN_MODDING.md`: quick-start, enforcement gradient (opaque→declared→parallel), API surface reference, determinism do/don't list (kotlin.math.*, coroutines, float precision, mutable references, collection iteration order), per-entity RNG guide.
- ✅ K3 tests: `ktPhysicsWanderSystem_accessIsNonOpaque` + `ktPhysicsWanderSystem_flatHashAcrossCoreCounts` at `.at(1).at(2).at(4)`.

**Milestone K exit: ✅ COMPLETE (session 14, 2026-06-02).** Kotlin is a first-class authoring path with green cross-language equivalence gate, worked example exercising `lattice.math.*` + RNG, and porting doc. 62 tests green. Java authoring unaffected.

---

## 3. Milestone S — Live server integration  *(~2–3 sessions; do before Phase 6 is meaningful)*

**The "cover everything" gap:** the multi-region parallel engine is proven in tests + benchmark but is **not wired into live `MinecraftServer.tickServer`** — only the single Phase-1 `MovementSystem` carve is. This is implicit in HANDOFF; promote it to a named milestone.

- MC entities ↔ ECS region stores: sync-in before `coordinator.tick()`, apply-out after (generalize the Phase-1 `syncFromMC`/`applyToMC` pattern to N regions and N components).
- `RegionCoordinator` driven from the patched tick loop (extend patch 0004 family).
- **`GlobalTickThread`** (Folia's pattern): player join, world save, console — owns no chunks, runs the non-regionalizable work (§2.2).
- `LatticeServer` → `AutoCloseable` (the standing open item) and propagate pool shutdown.

**Tests:** a live multi-region server run reproduces a recorded baseline hash sequence (the Phase-1 replay-diff method, extended to the regionized live path); harness still green.

*Ordering note:* K is deferred. S is the next milestone after 4b, or can run first — they're independent once the decision is made. See §8 timeline.

---

## 4. Milestone 4b — Dynamic split/merge  *(HIGH VARIANCE; 3–5 sessions — the design's hardest invariant)*

§1.6 / Tension #1: region boundaries may change *scheduling* but **never** *results*. **Test-first — the oracle precedes the mechanism.**

- **4b.0 — Write the oracle test FIRST.** A scenario that *splits a region at tick K* must produce a world-state hash sequence **identical** to (a) the same scenario that never splits, and (b) the existing static-two-region run. The split/merge code is only correct if it passes this. Do not write split machinery before this test exists and fails for the right reason.
- **4b.1 — Atomicity:** split/merge happens only at a phase/commit boundary; no system ever observes a half-split world.
- **4b.2 — Pure assignment:** post-split entity→region mapping is a pure function of position / stable id, never thread arrival.
- **4b.3 — RNG keying audit (the subtle trap) ✅ DONE:** Entity-scoped streams (`forEntity`) key on `entityId` only — no regionId, split-invariant by construction. The real gap was that a new scheduler after a split starts at `tickCount=0` instead of the global tick, causing stream divergence at tick K. Fixed: `splitRegion` now calls `newRegion.scheduler().setTickCount(src.scheduler().tickCount())`. Locked in by `split4b3_rngPerEntity_hashFlatAcrossSplitNeverSplitAndStatic` (3-way flat hash: never-split / split-at-K / static-two-region, 55 tests green). No region-scoped RNG exists in the engine; `LatticeRng` javadoc documents the constraint to prevent future regression.
- **4b.4(a) — Spatial region model ✅ DONE (session 17):** `RegionCoordinator.repartitionByPosition(Function<Position,Long> assigner)` — scans all entities with `Position`, migrates any in the wrong region (component data only; inbox transfer is caller's responsibility). Tests: `repartitionByPosition_migratesAndIsIdempotent` (entity stays / entity migrates / idempotent second call), `repartitionByPosition_unknownTargetRegion_throws` (IAE on unregistered target), `spatial4b4_repartitionByPosition_hashFlatAcrossAllConfigs` (3-way §1.6 oracle; discriminating stranding failure confirmed). `entityId % N` still used in `LatticeServer.regionFor()`; replacing with spatial routing in the live path is ecosystem-cut work.
- **4b.4(b) — Folia adjacency invariant:** a ticking region may not grow; may not begin ticking adjacent to another ticking region; adjacent regions are forced to merge; own a buffer of chunks beyond the perimeter. **Deferred to Phase-6 pre-work** — this protects shared mutable chunk *block* state that doesn't exist until the Phase 6 block cascade.

**Tests:** the 4b.0 oracle + property tests for each invariant + harness at N cores. Flat hash through a split and a merge is the exit gate.

---

## 5. Milestone 4d — Subsystem cleanses  ✅ COMPLETE *(session 15, 2026-06-02)*

- **§2.3 entity-column single-writer:** `ComponentStore.assertWritable()` added — reuses `LatticeRng.IN_SYSTEM_THREAD` to detect direct store writes from system bodies. Called from `spawn()`, `kill()`, `set()`, `remove()`. No false positives in `applyCommits()` (flag cleared before it runs). Test: `componentStore_directWriteFromSystemThread_throws`.
- **§2.4 stateless lighting (reference mod):** `KtLightingSystem` in `examplemod/` — `Phase.LIGHTING`, `reads(BlockState) + writes(LightData)`. Both intra- and cross-region paths use `commit.message() + view.inbox()` (uniform model, §1.6). `BlockState` and `LightData` are `@JvmRecord` data classes. Tests: `ktLightingSystem_flatHashAcrossCoreCounts` (B-axis flat hash via RegionCoordinator) + `ktLightingSystem_crossRegionEquivalentToIntraRegion` (§1.6 oracle).

**Key implementation constraint discovered:** `ChunkedView.query()` returns the precomputed chunk entities (those with ALL reads ∪ writes) regardless of the queried type. Systems must ensure all processed entities carry ALL declared components; entities with only a subset will cause the system to be skipped in parallel mode.

---

## 6. Phases 5 & 6 — sketched; design §5 is authoritative

Detailed planning from here would be false precision. Sequence and headline only:

### Phase 5 — Native worldgen acceleration *(~3–4 sessions)*
FFM (`Arena`/`MemorySegment`) off-heap SoA buffers sharing the ECS column layout → scalar Java noise kernel as **oracle and fallback** → optional Vector API (soft dep, `--add-modules jdk.incubator.vector`) and optional native/GPU shim, both behind a runtime capability probe. Worldgen is the *only* contract-legal acceleration target (§4.1). **Tests:** scalar oracle bit-check; accelerated-vs-scalar within fenced tolerance; capability-absent fallback verified.

> **Architecture note (2026-06-02):** Phase 5 should be delivered as a **first-party reference mod**, not as engine-internal code. The engine provides an off-tick computation hook (FFM-capable, determinism-fenced zone); the noise kernel and GPU shim live in a separate subproject/mod that uses that hook. This keeps the engine boundary clean: the loader is the API; acceleration is a mod. Reconsider the Phase 5 design with this framing before writing engine-level noise code.

### Phase 6 — Block-update cascade + redstone partition hook *(4+ sessions; scoped honestly)*
Block updates enqueue rather than recurse; `BLOCK_FX` sub-phases; firing order a deterministic function of position. Partition hook for *independent* networks; **within one coupled network it stays serial — the redstone wall (§2.5), not solved, by the nature of the problem.** Adopt Alternate Current-style update reduction to lower the serial cost. **Tests:** independent-network parallelism flat hash; within-network serial correctness. *Prerequisite: Milestone S (block updates need the live tick loop to be meaningful).*

---

## 7. Cross-cutting test strategy

The `DeterminismHarness` is the gate at **every** milestone — green means "this change altered no behavior," the project's core promise. Every milestone adds tests *of its own kind*:

| Milestone | New test kind | The thing it proves |
|---|---|---|
| K | Cross-language equivalence (Kotlin twin == Java hash) | Kotlin layer is pure convenience |
| S | Live-server replay-diff (regionized) | Engine works in the real tick loop |
| 4b | Split/merge oracle (split == never-split == static) | §1.6 — partition is outcome-neutral |
| 4d | Lighting flat-hash + cross==intra region | Cleanse preserved determinism |
| 5 | Scalar-oracle bit-check + fenced tolerance | Acceleration stays inside the fence |
| 6 | Independent-network parallel; within-network serial | Honest redstone limit |

**Kotlin determinism do/don't (goes in `KOTLIN_MODDING.md`):**
- ❌ **`kotlin.math.{sin,cos,exp,…}` on the tick path** — delegates to `java.lang.Math`, not `StrictMath` (§1.5). ✅ Use `lattice.math.*`. *Enforcement is honest:* a runtime detector here is harder than the RNG/thread detector (you can't cheaply intercept a static `Math.sin` without bytecode instrumentation) — so it's wrappers + doc + optional lint, **not** a runtime flag.
- ❌ **Coroutines on the deterministic tick path** — scheduling nondeterminism, same reasoning as SIMD/GPU (§1.5). Legal only in fenced off-tick zones (§4 IO/gen).
- ⚠️ **`data class` holding mutable references** (e.g. a `MutableList`) — breaks snapshot isolation. Keep components deeply immutable (`val` + immutable types). *Lower severity.*
- ⚠️ **Branching on collection iteration order** (`hashMapOf` etc.) — the commit sort already neutralizes iteration order *on the commit path*, so this only bites if mod *logic* branches on it. *Lower severity.*

---

## 8. Timeline (session-based, anchored to 2026-06-02)

Sessions, not calendar days — the repo works in sessions. Calendar is a rough guide assuming ~1 session/day cadence.

**Chosen direction (2026-06-02, session 16): deepen the engine.** Turn the proven synthetic-arena
PoC into a real spatial multicore server before attacking ecosystem risk — mods need a real server
to run in either way. K and 4d are already complete; the live thesis is proven on `entityId % N`
sharding with no spatial notion (4b.4). The next two milestones close that gap.

| Window | Milestone | Sessions | Confidence |
|---|---|---|---|
| ~~now~~ **✅ done** | **GlobalTickThread** — `vanillaTick.run()` before `coordinator.tick()` on calling thread; OPAQUE seam removed; 84 tests green | 1 | ✅ |
| ~~now~~ **✅ done** | **Phase 5 native worldgen PoC** — `OffTickContext` FFM seam; `PerlinNoise` scalar oracle; `VectorNoiseKernel` FMA shim; `NoiseKernelProvider` capability probe; 7 tests green; 91 total | 1 | ✅ |
| ~~now~~ **✅ done** | **Phase 5 throughput bench** — `WorldgenBenchmark` + `runWorldgenBenchmark` task; scalar ~45 Msamples/s; FMA shim ~33–35 Msamples/s (slower — perm lookups dominate; quantifies why native downcalls are needed) | 1 | ✅ |
| **now** | **Phase 6 block cascade** — block-update enqueue; `BLOCK_FX` sub-phases; deterministic firing order; §2.5 partition hook. Oracle-test-first (4b.0 method). | 4+ | Low |

*Done and out of the timeline:* **K** (Kotlin mod API, session 14), **4d** (cleanses, session 15), **S-complete** (session 16), **4b.4(a)** (spatial repartition mechanism, session 17), **Thread A** (DemoMovementSystem reference mod, session 18), **Thread B partial** (spatial API + non-inbox-mover gate, session 19), **Thread B complete** (`messageToEntity` entity-addressed messages + mixed-consumer §1.6 oracle, session 20), **`regionFor()` port** (`entityRegionIndex` map + `syncEntity` extraction + fail-first oracle, session 21), **GlobalTickThread** (vanilla tick moved to calling thread; OPAQUE seam removed; 84 tests green, session 22), **Phase 5 throughput bench** (`WorldgenBenchmark` + `runWorldgenBenchmark` task; scalar ~45 Msamples/s, session 24).

**4b.4 is the high-variance item** — the design calls split/merge "the single hardest invariant in
the whole design," and 4b.4 specifically needs a *spatial* region model the current `entityId % N`
PoC lacks. Treat the estimate as a placeholder; write the spatial-split oracle test first (the 4b.0
method) so difficulty surfaces early. **The "ecosystem cut" is the design's own Tension #3** ("a
multicore engine with no mods is a very fast empty server") promoted to a named milestone — it was
previously absent from the roadmap.

---

## 9. Immediate next action

**Phase 5 throughput bench: ✅ COMPLETE (session 24).** 91 tests green (unchanged). `WorldgenBenchmark` + `runWorldgenBenchmark` Gradle task. Scalar oracle: ~45 Msamples/s. FMA-only Vector shim: ~33–35 Msamples/s (**slower** — permutation-table lookups are scalar and dominate; FMA on the fade polynomial alone is not enough). Tolerance gate: PASS (max diff = 8.34e-07).

**Key finding:** the current `VectorNoiseKernel` is an architecture demonstration, not a performance win. A real throughput improvement requires native (C/CUDA) downcalls via `Linker.downcallHandle` (FFM §4) where the permutation table can be loaded into a SIMD gather register. This quantifies the motivation for GPU/native work in the Phase 5 long tail.

**Open items on the horizon (choose next):**

1. **Phase 6 block cascade + redstone hook** — the next major milestone; 4+ sessions; high variance. Oracle-test-first: write a failing `blockUpdate_firingOrder_deterministicAcrossCoreCounts` oracle before touching the update machinery. **This is the next major lift.**

2. **Phase 5 long tail (unblocked items):**
   - Native downcall via `Linker.downcallHandle` (C shim; quantified need: benchmark above)
   - Off-heap SoA buffers sharing ECS column layout (§4.2 story)
   - Both require effort; neither is a pre-Phase-6 blocker.

3. **4b.4(b) Folia adjacency invariant** — deferred to Phase-6 pre-work (needs chunk block state).

Per §8 timeline: Phase 6 is the natural next major lift. Phase 5 native downcall work can be interleaved but is not on the critical path for the engine's correctness story.
