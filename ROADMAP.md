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
| 4 — Inter-region parallelism (axis A) | ⚠️ **PoC exit met** (4a+4c+4e); 4b/4d/GlobalTickThread remain |
| S — Live server integration | ⚠️ **Core done** (LatticeServer redesign, multi-region wiring, 0005 patch); GlobalTickThread + close() deferred |
| 5 — Native worldgen | ⬜ not started |
| 6 — Block cascade + redstone hook | ⬜ not started |

**55 tests green** (`DeterminismHarnessTest` 23, `EcsTest` 11, `RegionCoordinatorTest` 15, `LatticeServerTest` 6).
Peak measured speedup **3.85×** at (A=4, B=2), flat world-state hash across all configs — the thesis is demonstrated for the PoC.

**The new directive (2026-06-02):** Kotlin becomes the **primary mod-development language**; Java stays fully supported. See Milestone K and `DECISIONS.md` 2026-06-02.
**Kotlin status: on standby.** Kotlin work is deferred until engine milestones stabilize. Do not drop the project bytecode target or add the Kotlin plugin until Milestone K is activated. See §2.

---

## 1. The one architectural decision this plan adds

**The deterministic engine stays Java. Only the mod-facing API (§3) becomes Kotlin-first.**

There are two layers, and only one moves:

- **Engine (Java, untouched):** `PhaseScheduler`, `ComponentStore`/`ComponentColumn`, `Commit`/`CommitBuffer`, `RegionCoordinator`/`Region`, `LatticeRng`, `WorldStateHasher`. This is the hot deterministic tick path, already audited for `strictfp` + `StrictMath` (§1.5). Rewriting it in Kotlin would be reckless churn against a contract that is green. **Do not touch it.**
- **Mod-facing API (§3, becomes Kotlin-first):** `Component`, `LatticeSystem`, `Access`, `View`, `Commit`, `Phase`, `@SystemDef`. A Kotlin front-end wraps these *same* Java types — idiomatic for Kotlin authors, compiling down to exactly the types the scheduler already reads. Java mods keep using the Java types directly.

"Kotlin as primary mod language" = **a Kotlin front-end over the same §3 model — not a rewrite, not a contract change.** This is consistent with "design doc wins": we are adding a front-end, not contradicting §3. The §3 code examples may later be re-illustrated in Kotlin (cosmetic).

**Toolchain status (resolved, no bytecode drop needed):** Kotlin 2.4.0-RC2 (2026) explicitly added `jvmTarget 26` support — the compiler can now generate Java 26 bytecode. When 2.4.0 ships stable, pin it and the engine's existing bytecode target requires no change. **Do not drop `--release` to 25.** The `DECISIONS.md` 2026-06-02 entry's `--release 25` plan is superseded by this; the rest of that entry (engine stays Java, mod-facing API goes Kotlin-first, determinism rules) stands unchanged.

---

## 2. Milestone K — Kotlin mod-development API  *(active — K1 ✅, K2/K3 next)*

**Status: K1 done (session 14, 2026-06-02).** Kotlin 2.2.0 is pinned (Kotlin 2.4.0 is not yet on Maven Central; update pin when it ships). jvmTarget=24 (Kotlin 2.2.0 max; see `gradle.properties` comment). Engine Java stays at 26. 57 tests green.

**When Kotlin 2.4.0 ships:** update `kotlin("jvm") version "..."` in `build.gradle.kts`, set `jvmTarget.set(JvmTarget.JVM_26)`, and remove `kotlin.jvm.target.validation.mode=warning` from `gradle.properties`.

### K1 — Toolchain + build ✅ *(session 14)*
1. ✅ Added `kotlin("jvm") version "2.2.0"` plugin, set `jvmTarget = JVM_24` (Kotlin 2.2.0 max). **No `--release` change on engine.**
2. ✅ **Interop proof:** `KotlinInteropTest` — Kotlin `data class` as `Component`, Kotlin lambda as `LatticeSystem`, `Access.builder()` via `::class.java`. Compiles and runs.
3. Layout deferred to K2: Kotlin source currently in `src/test/kotlin` (proof only); K2 adds the actual API surface to `src/main/kotlin` or a dedicated source set.

**Exit:** Kotlin 2.2.0 compiles against the engine at existing bytecode target; 55 prior Java tests still green + 2 new Kotlin interop tests = 57 total.

### K2 — Idiomatic Kotlin API surface *(1 session)*
- `Component` Kotlin idiom: `data class Position(...) : Component` with `val` props (immutability by construction — stronger than Java records permit).
- Reified extensions over `View`/`Commit`: `view.get<Position>(id)`, `view.query<Position, Velocity>()`, `commit.set(id, …)` — erase the `::class.java` boilerplate.
- **Access DSL:** `access { reads<Position>(); writes<Velocity>() }` building the identical `Access` object the Java builder produces.
- System authoring from Kotlin (interface impl and/or a `system(phase, priority) { view, commit -> }` builder).
- **`lattice.math`** — `StrictMath` wrappers (`sin`, `cos`, `exp`, …) as the idiomatic safe transcendental path for Kotlin mods. (The trap: `kotlin.math.sin` delegates to `java.lang.Math`, **not** `StrictMath`, silently violating §1.5.)

**Tests (this is the milestone's acceptance gate):**
- ⭐ **Cross-language equivalence:** a Kotlin `MovementSystem` twin produces a **bit-identical per-tick world-state hash** to the Java `MovementSystem`, through the existing `DeterminismHarness` at `.at(1).at(2).at(4)`. This single test *is* the proof the Kotlin layer is pure convenience that changed no behavior — the Kotlin analogue of the Phase-1 replay-diff. **Gate, not nice-to-have.**
- Access DSL builds an `Access` `equals`/conflict-identical to the Java builder's.
- Reified `query`/`get` return identical results to the Java calls.

### K3 — Porting guide + example Kotlin mod *(1 session)*
- A small example Kotlin mod (gravity + wander) exercising the full surface end-to-end.
- `KOTLIN_MODDING.md`: the §3.3 enforcement gradient in Kotlin terms (opaque → declared → parallel), plus the **determinism do/don't list** (see §7 below).
- **Tests:** example mod runs through the harness at 1/2/4 cores, flat hash.

**Milestone K exit:** Kotlin is a first-class authoring path with a green cross-language equivalence gate, a worked example, and a porting doc. Java authoring unaffected.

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
- **4b.4 — Folia invariant:** a ticking region may not grow; may not begin ticking adjacent to another ticking region; adjacent regions are forced to merge; own a buffer of chunks beyond the perimeter.

**Tests:** the 4b.0 oracle + property tests for each invariant + harness at N cores. Flat hash through a split and a merge is the exit gate.

---

## 5. Milestone 4d — Subsystem cleanses  *(~2 sessions)*

- **§2.3 entity-column single-writer:** mostly enforcement + docs — archetype columns are single-writer by construction (region owns its store). Add a dev-mode ownership assertion analogous to the existing `IN_SYSTEM_THREAD` detector.
- **§2.4 stateless lighting:** a `LIGHTING`-phase declared system, `read(BlockState in radius)` / `write(LightData)`, no global engine state (Starlight model). Cross-region light propagation is a deferred message (one-tick latency, acceptable per §2.4).

**Tests:** lighting system flat hash at 1/N cores; cross-region light propagation behaviorally identical to intra-region (the §1.6 discipline applied to lighting).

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

| Window | Milestone | Sessions | Confidence |
|---|---|---|---|
| **now → +2/3** | **S — Live server integration** | 2–3 | Medium |
| +2/3 → +7/8 | **4b — Dynamic split/merge** | 3–5 | **Low (hardest invariant — high variance)** |
| +7/8 → +10/11 | **K — Kotlin mod API** *(activate here)* | 3 | High (no engine changes) |
| +10/11 → +12/13 | 4d — Cleanses | 2 | Medium |
| +12/13 → +16/17 | 5 — Native worldgen | 3–4 | Medium |
| +16/17 → +21+ | 6 — Block cascade + redstone hook | 4+ | Low (scoped honestly) |

**4b is the high-variance item** — the design itself calls it "the single hardest invariant in the whole design." Treat its estimate as a placeholder, not a commitment; the 4b.0 oracle test will reveal the true difficulty early.

---

## 9. Immediate next action

**Milestone K — K2 (session 15).** K1 done: Kotlin 2.2.0 + interop proof, 57 tests green. Next: K2 idiomatic Kotlin API surface.

**K2 goals:**
- Add `src/main/kotlin` as the mod-API authoring path (or a dedicated `modApiKotlin` source set)
- Reified extensions: `view.get<Position>(id)`, `view.query<Position, Velocity>()`, `commit.set(id, …)`
- Access DSL: `access { reads<Position>(); writes<Velocity>() }`
- `lattice.math.*` StrictMath wrappers (`sin`, `cos`, `exp`, …) as the safe Kotlin tick-path API
- **Gate:** Kotlin `MovementSystem` twin produces bit-identical per-tick hash to Java twin through `DeterminismHarness` at `.at(1).at(2).at(4)`

**Mod-vs-engine boundary (K2/K3 planning):** `MovementSystem` (currently Java engine code) should become a first-party Kotlin demo mod when K lands. The engine is the API; game logic is a mod.
