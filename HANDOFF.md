# Dedicated server 0.1.0

See RELEASE.md for the build, smoke test and release scope. The local release passed 246
unit tests, 49 replay and benchmark checks, and the packaged server smoke test. The notes
below are historical.
The live terrain fixture now passes on one and four threads. Item movement hands off to
vanilla for the remainder of an item's tracked lifetime on uneven or uncaptured ground and
under roofs. Keep item flags disabled in production. Replays use isolated temporary worlds.

The client loader and further AI parallelism are separate work. Brain.Provider creates
activities per body, and GateBehavior owns its own ShufflingList. WardenAi still has a
static DIG_COOLDOWN_SETTER and Behavior.tryStart draws durations from level.getRandom().
Preserve those ordering constraints before moving behavior execution to workers.

---

# HANDOFF — session 64 (2026-10-02)

**Session 65c update — item-disappearing bug FIXED (dist defaults).** The user's "dropped items
disappear" was the item movement carve: no block collision, items lifted to the column's top surface
(roofs, treetops, out of caves). All item carves now ship off (`dist/lattice.properties`, asserted by
`LaunchTest`); `-Dlattice.terrainScenario` is a must-FAIL replayDiff line until item physics does
real collision. `-Dlattice.x=false` on the command line now really turns a flag off. 244 tests; the
targeted gates pass (test, liveScenario replayDiff, new must-FAIL terrain line); the full matrix was
not rerun because the change is defaults plus an opt-in fixture. The user's dist `lattice.properties`
(kept across `./gradlew dist`) was edited by hand to match. **Next** is unchanged: parallel mob AI
(audit GateBehavior/RunOne sharing first).

**Session 65b update — Phase A2b COMMITTED and GREEN (2dd94d5 + follow-up).** Full matrix **47
lines PASS** (adds `-Dlattice.benchMixed` at 1/4/8, mixed+varied+shuffle at 1/8/16, flat 8 vs 16).
Mixed fixture = 30 vanilla mob types incl. brain AI + riders. Two *vanilla* hash-run
non-reproducibilities fixed (1 core diverged from itself): `ShufflingList` unseeded RNG (now fixed
seed under `lattice.tickLimit`, patch 0046) and async outer-ring chunk loading (bench now loads
2 extra rings synchronously). New: `-PbenchVanilla` (carves off = honest baseline), per-run
`build/liveBench/run-<i>.log`. Corrected speedups at 16 threads vs baseline: flat 22.2 → 10.8
(2.05×), varied 28.8 → 17.9 (1.61×), mixed 43.4 → 34.8 (1.25×) — mixed is bounded by serial mob AI.
**Next:** parallel mob AI. FIRST audit shared mutable state: are `GateBehavior`/`RunOne`
(ShufflingList) instances per-brain or shared statically per type? If shared, their RNG is a shared
cursor (and `LegacyRandomSource` throws on multi-thread access) → needs per-entity keyed streams
before brains can tick in parallel; that decides what the oracle test must discriminate.

**Session 65 update — Phase A1+A2 COMMITTED and GREEN.** Full matrix 44 lines PASS (tests,
38 replayDiff incl. must-FAIL control, liveBench swarm, 4 parallelMobs liveBench lines incl.
`-Dlattice.benchVaried` + shuffle, must-FAIL unorderedTail). Parallel vanilla mob movement
(A1) + parallel block effects / push neighbours probe pass (A2), DECISIONS s65 A1/A2,
`ParallelMobMove`, patches 0044–0045. No mods, 300 ticks: flat 22.1 → 11.8 ms at 8 cores; varied
27.5 → 18.0. `parallelMobs=true` in dist defaults.
**Next (user order, memory feedback_phase_order):** rest of Phase A — block entities, random ticks,
redstone (profile first; mob AI is the largest serial piece) → B content API → C client loader →
D suites → THEN Lithium-style single-thread upgrades in core (+ replaceable-part hooks for
optimizer mods). Not pushed.

**State: COMMITTED and GREEN.** 242 tests; full matrix 40 lines PASS (tests + 38 replayDiff
gates incl. one must-FAIL negative control + liveBench 1-vs-4). This session turned Lattice into a
usable mod loader (milestones M1–M5, DECISIONS session 64):
- **M1** live integration: the pipeline runs on the normal server tick (ServerLevel hooks), not
  just the oracle. Found `Entity`/`ServerExplosion`/`ServerChunkCache` missing from the patchedMc
  include list (their patches were dead code). Snapshot capture uses `getChunkNow`.
- **M2** entity API: with mods loaded, every ticked overworld entity is mirrored (`EntityKind`,
  `Position`, `Velocity`, `Health`); mod writes are applied back (never players). `herd` test mod.
- **M3** `registerCommand` (Brigadier), `onServerStarted/Stopping/TickEnd`, MC-free `ServerInfo`,
  `/lattice` status command. `-Dlattice.dispatchCommand` runs console commands at tick 1.
- **M4** `publishToMavenLocal` → `lattice-api`; `examples/regen-mod` standalone mod;
  `./gradlew dist` → `build/dist/lattice-server` (start.sh + lattice.properties via `Launch`).
- **M5** `./gradlew liveBench`: 2000 AI mobs + `swarm` mod; parallel step 23.6 → 6.8 ms (1 → 8
  cores), MSPT 46.5 → 31.2; hashes identical. Remainder = serial vanilla mob AI (honest limit).
  Baseline, same fixture, no mods: vanilla 22.2 ms vs Lattice dist defaults 22.0 ms (neutral).
  Dist re-verified on M5 defaults (regions=1, schedCores=16) with regen-mod: /lattice + /regen reply.

**Not pushed.** Commits since e60b3c1 are local on `feat/block-writes-spatial-regions`.

**Next (if continuing):** vanilla mob AI is the serial floor — carving goal selection / pathfinding
into systems is the next big MSPT win (huge, §2-style cleanse). Smaller: per-player client-visible
`/lattice` perf readout; a mod-defined component persistence story (mod components die with the
server); Fabric-style mixins remain out of scope.

## Previous session (63, 2026-10-01) — superseded, kept for context

**State: COMMITTED and GREEN.** 236 tests; full matrix 32 gates PASS at 63c. This session:
- 63a §3 mod loader; 63b §2.8 event bus + §2.5(b) partition hook (DECISIONS 63a/63b).
- 63c §1.6 chunk ownership: `ecs/ChunkOwnership` is the one chunk→region authority; under
  `spatialRegions` split/merge move chunks (queues + snapshots follow), entities follow chunks.
  Oracle `-Dlattice.checkOwnership` (entities and queued chunk state in their chunk owner; throws
  on the pre-63c split code and when the rehome is skipped). Falls apply in global schedule order
  (`PendingFall.seq`). MergeSystem honours `ItemEntity.target`. Merge scan order argued out of
  scope (policy fidelity, not determinism). replayDiff caches the vanilla baseline
  (`-PreplayDiffFresh` to bypass). DECISIONS 63c.

**Tooling:** `scripts/rd.sh <flags> [-- pattern]` = one targeted replayDiff + carved-log grep;
`scripts/gates.sh` = full matrix (tests + 31 replayDiff gates = 32). Full matrix only at milestones. README has
the user-facing testing/usage guide.

**Open (conditional, nothing to do until triggered):** end-of-tick light settle barrier once a
carved mechanic reads light (DECISIONS 62c); porting vanilla's merge section-walk order with the
item policy port (DECISIONS 63c); engine decision events and a live mod-partitioner gate with the
first carve that needs them (DECISIONS 63b).

## Previous session (62d, 2026-10-01) — superseded, kept for context

**State: COMMITTED and GREEN.** 216 tests; full matrix 24 gates PASS at 62b (62c/62d ran targeted gates — rerun the full matrix at the next milestone). **§2.5 (sub-track D) CLOSED:**
every vanilla scheduled-tick and block-event queue is Lattice-owned under
`-Dlattice.blockTicksCarved` / `-Dlattice.blockEventsCarved` / `-Dlattice.fluidCarved`; fire,
redstone and pistons run vanilla's own handlers off engine queues (behaviour = mod policy).
New gates: `-Dlattice.blockTickScenario=true -Dlattice.hashBlocks=true -PlatticeTickLimit=100
-Dlattice.blockTicksCarved=true -Dlattice.blockEventsCarved=true -Dlattice.fluidCarved=true`, at
regions=1 and `-Dlattice.regions=4 -Dlattice.schedCores=4`. Negative controls
(`-Dlattice.blockTicksDrop`, `-Dlattice.blockEventsDrop`) must FAIL. DECISIONS.md session-62b.

**Tooling:** all `-Dlattice.*` flags forward automatically (no per-flag lists in
`build.gradle.kts`). `scripts/rd.sh <flags> [-- pattern]` = one targeted replayDiff + carved-log grep
(server stdout is in `build/replayDiff/carved.log`, not the Gradle log). `scripts/gates.sh` = full
matrix.

**Next (scope-triaged against lattice-design.md):**
1. ~~E-lighting~~ DONE 62c: `-Dlattice.hashLight` in both blockTick gates (DECISIONS 62c). Open:
   end-of-tick light settle barrier once a carved mechanic reads light.
2. ~~B2 GameRules freeze~~ DONE 62d: `View.gameRules()` (DECISIONS 62d).
3. Mod loader + event bus (§2.8) + redstone partition hook (§2.5b) — one track, mod-facing API.
4. Honest-scope gaps: regionForChunk vs split/merge, density split partition, MergeSystem.
5. Vanilla-baseline cache for replayDiff (halves gate time) — validate cached vs fresh once.

## Previous session (62, 2026-10-01) — superseded, kept for context

**State: COMMITTED and GREEN.** 213 tests, full matrix 22 gates PASS (the session-61 nineteen plus
three water gates). §2.5 sub-track D **water carve landed**: water scheduled ticks are owned by
Lattice end to end — intercepted at `ServerLevel.fluidTicks.schedule` into region queues
(vanilla `(pos,type)` dedup + `(triggerTick, priority, subTickOrder)` drain order), resolved by the
MC-free `ecs/FluidTickResolver` (line-by-line `FlowingFluid` port over region snapshots, per
connected component), committed through the real vanilla calls after each tick's read set is
validated against the live level. Unmodelled/uncaptured/desynced components fall back to
vanilla `tickFluid` in the same drain slot, so exactness never depends on the model's coverage.
Gates (`-Dlattice.fluidScenario=true -Dlattice.hashBlocks=true -Dlattice.fluidCarved=true
-PlatticeTickLimit=60` +): `-Dlattice.fluidForceFallback=true`; `-Dlattice.fluidStrict=true`
(0 fallback/desync, else throws); strict at `-Dlattice.regions=4 -Dlattice.schedCores=4` (the
channel crosses chunk 0→1, which are different regions). Full writeup: DECISIONS.md session-62.

## Previous session (61, 2026-07-21) — superseded, kept for context

**State: COMMITTED and GREEN, no known-failing probes remaining.** 197 tests (196 + 1 new cascade
discriminator), full matrix now 19 gates PASS (the session-60 seventeen, plus `fallingStackScenario`
promoted from known-failing to must-pass in both its regions=1 and regions=4/schedCores=4 forms).
Branch `feat/block-writes-spatial-regions`. This session closed the neighbor-update cascade that
session 60 deliberately left open: `FallingBlockFxSystem` now does a same-tick fixpoint pass (a
local vacated-position overlay, re-tried until stable), and a second dedup guard in
`stageFallingBlockSchedule` (against `resolvedFalls[ri]`, not just `pendingFalls[ri]`) closes a
phantom-duplicate-entity bug the fixpoint's own gate run surfaced. Full writeup: DECISIONS.md,
2026-07-21 (session-61 entry, top of file — supersedes session 60's "defer the fix" decision).

**Honest scope reframe, confirmed at the design level (not by probing):** a falling-block cascade
is always vertical, so every position in a stack shares one `(x, z)` — one chunk, one region, by
the chunk-ownership invariant. A cross-region falling-block cascade is **structurally unreachable
for this mechanic**, not merely untested — do not build a probe for it. The real cross-region
frontier for the rest of §2.5 is horizontal-propagation mechanics (redstone, fluids, fire), where
neighbor updates genuinely cross chunk boundaries.

## Previous session (60, 2026-07-21) — superseded, kept for context

**State at the time: COMMITTED and GREEN on everything except one deliberately-left-failing
probe.** 196 tests, full 17-gate replayDiff matrix PASS (unchanged from session 59). Ran the
discriminating probe for sub-track D's neighbor-update cascade *before* building anything, per 4b.0
— the probe came back genuinely failing (`-Dlattice.fallingStackScenario`, diverging from tick 2,
never reconverging through tick 15) rather than trivially green, confirming the cascade gap was
real. Framed the fix as multi-session work and deliberately deferred it. **Session 61 disagreed
with that framing and closed it in one session** — see above and DECISIONS.md session-61 entry for
why the "multi-session" estimate was too conservative once the 4b.0 prerequisite (a failing-for-
the-right-reason test) was already in hand.

## Previous session (59, 2026-07-19) — superseded, kept for context

**State: COMMITTED and GREEN.** 196 tests, full 17-gate replayDiff matrix PASS (the session-58
fifteen plus two new falling-block gates this session). Landed §2 sub-track D's **first slice**:
`FallingBlock`'s scheduled tick is now genuinely owned by Lattice (`FallingBlockFxSystem`,
region-owned queue) rather than vanilla's `LevelTicks` — vanilla's own registration is suppressed
under `-Dlattice.fallingBlockCarved`, so vanilla's scheduler never fires it at all. Discovered and
fixed a harness prerequisite along the way: the replayDiff scenario chunk's `PLAYER_LOADING` ticket
(no `FLAG_SIMULATION`) made vanilla's own scheduled block ticks structurally inert everywhere, not
just for this fixture — `ServerLevel.latticeShouldTickPosition` fixes that (harness-only, zero
live-server behavior change). Full writeup: DECISIONS.md, 2026-07-19 (session-59 entry). Advisor
consulted three times this session, each catching a real design flaw before further work was built
on it — see DECISIONS.md for the full sequence.

## Previous session (58, 2026-07-19) — superseded, kept for context

**State at the time: COMMITTED and GREEN.** 192 tests, full 15-gate replayDiff matrix PASS (the
session-57 thirteen plus two new lifecycle gates). Landed §2 sub-track C (entity lifecycle
reconciliation — `LatticeServer.reconcileEntityLifecycle`): an entity MC stops reporting (player
pickup, fire death, projectile impact, any vanilla mechanic Lattice doesn't model) is now
`kill()`ed from every region's `ComponentStore` the very next `syncFromMC`, instead of lingering
forever and corrupting systems that scan a region's full store (e.g. `MergeSystem.resolve`). Full
writeup: DECISIONS.md, 2026-07-19 (session-58 entry). User context that session: asked for the
project's honest trajectory toward a mod loader (zero mod-loader code after 7 weeks/109 commits)
and explicitly chose to keep cleansing rather than start the mod loader early — advisor picked
sub-track C over D as the contained, well-scoped next increment at the time.

## Previous session (57, 2026-07-19) — superseded, kept for context

**State at the time: COMMITTED and GREEN.** 189 tests, full 13-gate replayDiff matrix PASS 30/30 (the
session-55 eleven plus two new isolation gates added during that session's diagnosis). Landed §2.1
step 3 (`RegionBlockSnapshot` stops re-syncing already-owned block sections from `Level`) — the
exact increment session 56 attempted and reverted the same day. Session 56's own framing of the
blocker turned out to be wrong on two counts (see DECISIONS.md, 2026-07-19 session-57 entry, for
the full writeup):

- Sub-track D's generic mechanism (§2.5 region-owned update queue) already existed from
  historical "Phase 6" work, well before session 55 — "NOT STARTED" was inaccurate. What's
  missing is real vanilla mechanics ported onto it, which is narrower and separate from what
  actually blocked step 3.
- The actual blocker was a hand-written oracle-scenario fixture (patch `0021`'s tick-5 vanilla
  guard), not a vanilla mechanic — fixed by routing it through `Commit` in every carved-mode
  process (`LatticeServer.RUNS_ECS_PIPELINE`) instead of a raw `level.setBlock` fallback.

A second, independent gap was found mid-verification (cross-region block-write propagation —
`applyBlockWrites` only updated the writing region's own snapshot) and fixed in the same session.
An honest post-fix check found the full gate matrix no longer discriminates step 3's clobber-guard
on its own (put vs `putIfAbsent` both now pass) — documented rather than hidden; see DECISIONS.md.

## Session 56 (2026-07-19) — superseded, kept for context

**State at the time: GREEN, no new mechanism shipped** — session 56's attempt at this same
increment was rejected by the gate matrix and reverted; its own diagnosis of *why* (blamed on
missing sub-track D) was itself corrected this session. Kept below for the historical narrative,
not as current guidance — see the sub-track table further down for the corrected state.

## Session 55 (2026-07-12) — for context, unchanged since

**State: COMMITTED and GREEN.** 187 tests, all eleven replayDiff gates PASS 30/30.
Continued autonomously from session 54's stated next step ("fuller split/merge policy + multi-chunk
oracle") under the user's standing instruction to work until the entire project is done, checking
in at natural milestones. Both halves of that roadmap item are now closed.

## What landed (session 59)

### §2 sub-track D, first slice — Lattice-owned falling-block scheduled tick

Full writeup: DECISIONS.md, 2026-07-19 (session-59 entry). Summary:

- **Harness prerequisite (blocks all of §2.5, not just this fixture):** the replayDiff scenario
  chunk loads via `PLAYER_LOADING` with no `FLAG_SIMULATION`, which gates vanilla's own
  `LevelTicks` (`ServerLevel.blockTicks`, predicate `isPositionTickingWithEntitiesLoaded`) closed
  — vanilla's scheduled block ticks structurally never fire in this harness, for any position, at
  any tick count. Fixed with `ServerLevel.latticeShouldTickPosition(long)`: returns `true`
  unconditionally under `-Dlattice.tickLimit`, defers to the real gate otherwise (no live-server
  behavior change). Confirmed via an 8-tick vanilla-only run before the fix (sand never fell) and
  after (fell at tick 2, matching real vanilla physics once driven).
- `FallingBlock.onPlace`/`updateShape`, under `-Dlattice.fallingBlockCarved`, call
  `LatticeServer.stageFallingBlockSchedule(...)` instead of vanilla's `scheduleTick` — vanilla's
  `LevelTicks` never learns about the position, so `FallingBlock.tick()` is never invoked by
  vanilla for it. Lattice's own `FallingBlockFxSystem` (new, `Phase.BLOCK_FX`, per region) is the
  sole driver: decrements a delay countdown, re-checks eligibility ("is air below" — narrowed
  scope, see honest caveats) against the **frozen** `RegionBlockSnapshot` when it reaches zero.
  Host-side (`LatticeServer.applyFallingBlockFalls`) calls the real
  `FallingBlockEntity.fall(level, pos, state)` for each resolved fall (bundles block mutation +
  entity spawn in one vanilla-identical call), then syncs every region's `blockSnapshots[]`.
- **A genuine one-tick physics-lag bug caught by the fail-first gate itself:** vanilla's
  `blockTicks.tick()` fires before that same tick's entity-tick pass, so a freshly-spawned
  `FallingBlockEntity` gets its own gravity tick the same tick it's created; Lattice's resolution
  happens after `coordinator.tick()` (after that pass already ran), so the entity permanently
  lagged vanilla by one tick of physics. Fixed by manually invoking
  `serverLevel.tickNonPassenger(entity)` once, immediately after creating it. Verified the
  gravity/drag arithmetic by hand before applying; replayDiff PASS confirmed it.
- Three advisor consultations this session each rejected a flawed design before code was built on
  it: (1) "relocate a side effect, vanilla still decides timing" was correctly called a no-op
  relocation, not a cleanse; (2) a cross-region firing-order oracle for two independent falling
  blocks was correctly called vacuous/contrived (no physical result depends on their order; a
  shared-list race tests plumbing, not §2.5, and can false-green); (3) confirmed the harness fix
  was the right next step once the PLAYER_LOADING/LevelTicks gate was traced empirically.
- **Honest scope:** eligibility narrowed to "air below" (not vanilla's full `isFree` —
  fire/liquid/replaceable unmodeled, since `BlockSource` stays MC-free by design); no cross-region
  firing-order proof attempted (Phase 6's Oracles 6/7 already proved that generic property for
  synthetic payloads — advisor explicitly de-scoped re-proving it here); the neighbor-update
  cascade case (vertical block stacks) is untouched — that's the "redstone wall" the design doc
  already flags as unsolved, not a small extension.

## What landed (session 58)

### §2 sub-track C — entity lifecycle reconciliation

Full writeup: DECISIONS.md, 2026-07-19 (session-58 entry). Summary:

- `LatticeServer.reconcileEntityLifecycle(Set<Long> liveIds)` — new package-private method,
  called from `syncFromMC` right after the entity-collection pass. Sweeps every region's
  `stores[i].entityIds()` and `kill()`s any id no longer in the current tick's live MC set.
- New oracle fixture `-Dlattice.lifecycleScenario`: two stationary STONE items (S, G), G
  discarded directly at tick 5 as a stand-in for any MC-side removal Lattice doesn't model.
  Needs `-PlatticeTickLimit=45` (default 30) — the divergence fires at tick 40 (unmoved-item
  merge cadence). Verified fail-first: mismatched from tick 41 before the fix, confirmed via
  `-Dlattice.hashVerbose=true` that the missing entity was exactly S (id=14), not a coincidental
  divergence.
- Gotcha hit mid-session: the fixture initially passed *vacuously* because `-D` scenario flags
  need adding to **two** separate forwarding allowlists (`replayDiff`'s `scenarioArgs` AND
  `runServer`'s own list) — missed the second one at first, giving a false "loaded ≠ load-bearing"
  green. See "Critical invariants" below.
- Swap-test discipline applied: temporarily made the region sweep cover only region 0 under
  `-Dlattice.regions=2` — confirmed that variant of the gate FAILS as expected, then reverted.

## What landed (session 57)

### §2.1 step 3 — RegionBlockSnapshot stops re-syncing owned sections from Level

Full writeup: DECISIONS.md, 2026-07-19 (session-57 entry, top of file). Summary:

- `LatticeServer.RUNS_ECS_PIPELINE` — new predicate (`MOVEMENT_CARVED | AGE_CARVED |
  PICKUP_CARVED | HEALTH_CARVED | BLOCK_WRITE_CARVED`), single source of truth for "does this
  process have a live `Commit` pipeline." Replaces three independently hand-copied OR chains.
- `BlockCopySystem` now registers whenever `RUNS_ECS_PIPELINE`, not only `BLOCK_WRITE_CARVED` —
  every carved-mode process routes the oracle's tick-5 ICE fixture through `Commit`, never the
  raw MC-patch fallback (which now fires only in a genuinely-vanilla process with no `Commit`
  pipeline at all — patch `0021`'s guard narrowed accordingly, regenerated as new patch `0031`).
- `applyBlockWrites` now applies every staged write to **every** region's `blockSnapshots[]`, not
  only the writing region's — found mid-verification via the `regions=2` isolation gate (see
  "Critical invariants" below).
- `RegionBlockSnapshot.adoptCapturedSection` (`sections.putIfAbsent`) — session 56's step 3,
  re-applied unchanged; this time the full gate matrix holds.
- **Honest caveat, not swept under the rug:** the full `replayDiff` matrix no longer
  discriminates the clobber-guard on its own (verified: swapping `putIfAbsent`→`put` still passes
  every gate) — a direct consequence of every carved-mode block mutation now being fully
  `Commit`-native. The clobber-guard is still directly unit-tested. See DECISIONS.md for what
  would make this live-discriminating again.

## What landed (session 55, 2026-07-12)

### Increment (a): Multi-chunk oracle — lift the single-loaded-chunk constraint

Full writeup: DECISIONS.md, 2026-07-12 first entry. Summary:

- `-Dlattice.multiChunkScenario` loads a second chunk at `(spawnChunk.x(), spawnChunk.z()+1)`
  (north, not east — checked via a `regionForChunk` hash calc to land in a *different* region
  than the spawn chunk at `numRegions=4`) using the same synchronous ticket+FULL-wait pattern the
  spawn chunk already uses, and spawns a moving item in it.
- **A second advisor pass caught the first commit's discriminator was inert**: `FULL=true` proves
  the chunk loaded, not that the friction-block-capture path was exercised. Verified directly
  (swap ICE↔GRASS_BLOCK, diff the carved hash sequence) — byte-identical in the first commit,
  because the item moved off its single placed block-column before ever sampling it. Fixed by
  widening to a 5-column strip; re-verified the swap now changes the hash starting tick 2.
- New standing discipline (documented in DECISIONS.md): a "loaded"/"present" check proves a
  fixture exists, not that the mechanism under test is load-bearing — always diff the carved
  output under a deliberate input swap before trusting a new discriminator.
- No new `SplitMergePolicy` — uses the *existing* static `regionForChunk` hash partition.

### Increment (b): Density-driven split/merge policy

Full writeup: DECISIONS.md, 2026-07-12 second entry. Summary:

- **Advisor rejected building this on top of (a)** (chunk-owned regions via
  `-Dlattice.spatialRegions` + the multi-chunk scenario). `regionForChunk` is a `final` static
  hash function with no awareness of live split/merge topology; a one-run confirmation
  (`-Dlattice.dynamicSplitMerge=true -Dlattice.spatialRegions=true -Dlattice.regions=2`) passed
  only vacuously (the single-chunk scenario puts everyone in one region, so the auto-drive and
  the policy never actually disagree). With real cross-chunk spread this would throw or silently
  undo the policy. **Decoupled**: (b) keeps `DYNAMIC_SPLIT_MERGE`'s existing shape (numRegions=2,
  no spatial regions, id-parity split predicate, original single-chunk scenario) and changes only
  the *trigger* — region entity-count thresholds instead of scripted tick numbers.
- Thresholds chosen from real instrumented data, not guesswork: region counts drop from 13→12
  (tick 2 TNT/bomb explosion) →9 (tick 25 near-death item expiry, ids 1/2/3). `MERGE_LOW_THRESHOLD
  =4` fires the merge when region 1 hits 4 (tick 26, real crossing); `SPLIT_HIGH_THRESHOLD=8`
  fires the re-split the next tick once the consolidated region 0 hits 9 (tick 27).
  Decisions are logged with the observed count for causality (see Gate table).
  Firing tick moved from 10/20 to 26/27 as a result — earlier tick range now has no topology
  change, which is fine since the trigger, not the timing, is what's being proven.
- Honest scope, documented in code: the *trigger* is density-driven; the *partition* within a
  split is still `entityId % 2` (`SplitMergePolicy.decide` has no store/position access).
- `densityMergeShouldFire`/`densitySplitShouldFire` extracted as static, unit-testable methods
  (10 new tests) since `DYNAMIC_SPLIT_MERGE` itself is a class-load-time flag that can't be
  toggled per-test.

## Gate results, session 61 (full matrix — all PASS; fallingStackScenario promoted to must-pass)

| Command | Result |
|---|---|
| `./gradlew test` | 197 tests GREEN (196 + 1 new `FallingBlockFxSystemTest` cascade case) |
| All 17 session-60 gates below | PASS, no regressions (re-ran the full sweep after the `FallingBlockFxSystem.run()` restructure; session-59's two falling-block gates are the direct regression check for the restructure) |
| **Promoted gate:** `./gradlew replayDiff -Dlattice.fallingStackScenario=true -Dlattice.fallingBlockCarved=true` (30 ticks) | PASS 30/30 — was FAILING from tick 2 (session 60); diagnosed at `-PlatticeTickLimit=10 -Dlattice.hashVerbose=true`: first fix (fixpoint alone) moved the failure to tick 4 (a phantom third `FallingBlockEntity`), second fix (`resolvedFalls` dedup guard) closed it fully |
| **Promoted gate:** `./gradlew replayDiff -Dlattice.fallingStackScenario=true -Dlattice.fallingBlockCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 — proves the intra-region cascade holds under N-core scheduling concurrency; **not** a cross-region proof (a vertical stack is always intra-region by chunk ownership — see "Critical invariants") |

## Gate results, session 59 (full matrix — all PASS; 2 new falling-block gates)

| Command | Result |
|---|---|
| `./gradlew test` | 196 tests GREEN (192 + 4 new `FallingBlockFxSystemTest` cases) |
| All 15 session-58 gates below | PASS, no regressions (the `ServerLevel` predicate change is always-on under `-Dlattice.tickLimit`, so it touches every gate — specifically re-checked the cactus fixture's own SAND block: now genuinely fires its scheduled tick, correctly stays put since its below-block is solid) |
| **New gate 1:** `./gradlew replayDiff -Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true` (default 30 ticks) | PASS 30/30 — diagnosed at `-PlatticeTickLimit=10 -Dlattice.hashVerbose=true` first: FAILED from tick 2 before the one-tick physics-lag fix, and again exposed the position-dedup gap on advisor review (fixture-masked, not gate-visible — see DECISIONS.md) |
| **New gate 2:** `./gradlew replayDiff -Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 10/10 (no regression under concurrency — not the primary proof for this slice; see DECISIONS.md on why cross-region ordering was de-scoped) |

## Gate results, session 58 (full matrix — all PASS; 2 new lifecycle gates)

| Command | Result |
|---|---|
| `./gradlew test` | 192 tests GREEN (189 + 3 new `reconcileEntityLifecycle` tests) |
| All 13 session-57 gates below | PASS, no regressions |
| `./gradlew replayDiff -Dlattice.mergeCarved=true -Dlattice.lifecycleScenario=true -PlatticeTickLimit=45` | PASS 45/45 — FAILED (mismatch from tick 41) before the fix |
| `./gradlew replayDiff -Dlattice.mergeCarved=true -Dlattice.lifecycleScenario=true -PlatticeTickLimit=45 -Dlattice.regions=2` | PASS 45/45 — FAILED under the deliberate region-0-only swap-test |

## Gate results, session 57 (full matrix — all PASS 30/30)

| Command | Result |
|---|---|
| `./gradlew test` | 189 tests GREEN (187 + 2 re-added `RegionBlockSnapshotOwnershipTest` cases) |
| `./gradlew replayDiff` | PASS 30/30 — the gate session 56 regressed |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=2` | PASS 30/30 — new isolation gate; FAILED before the cross-region propagation fix (see DECISIONS.md) |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 — FAILED before the cross-region propagation fix |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.coordCores=2` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

## Gate results, session 55 (2026-07-12; historical, superseded test count above)

| Command | Result |
|---|---|
| `./gradlew test` | 187 tests GREEN (177 + 10 new density-policy unit tests) |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (cross-chunk-region proof) |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 — now density-triggered; carved.log shows `MERGE fired at tick=26 region1Count=4` and `SPLIT fired at tick=27 region0Count=9` |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.coordCores=2` | PASS 30/30 — schedule-invariance check: identical fire-ticks (26/27) and identical observed counts under real 2-core concurrent region ticking |
| `./gradlew replayDiff` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

## Critical invariants (do not break)

Carried forward from session 55 (all still hold) **plus new ones from sessions 57-61:**

- **`LatticeServer.stageFallingBlockSchedule` has TWO dedup guards — do not collapse them into
  one.** The `pendingFalls[ri]` guard (session 60) catches a second schedule call while the
  original entry is still pending. The `resolvedFalls[ri]` guard (session 61) catches a
  *different* window: a re-entrant schedule call for a position that already resolved *this same
  tick* (via `FallingBlockFxSystem`'s fixpoint) but whose real Level mutation hasn't happened yet
  — this happens when `applyFallingBlockFalls`'s real `level.setBlock` call for an earlier-resolved
  position fires vanilla's still-live neighbor-update propagation back into this same patch hook,
  for a position `pendingFalls` can no longer see (its entry already fired and was removed). A
  future "simplify these two near-identical loops into one" cleanup will silently reintroduce the
  phantom-duplicate-`FallingBlockEntity` bug session 61 fixed — see DECISIONS.md session-61 entry
  for the full trace of why the windows are genuinely different, not redundant.
- **`LatticeServer.stageFallingBlockSchedule` must dedup by position before appending to
  `pendingFalls`**, mirroring vanilla `LevelChunkTicks.schedule`'s `(type, pos)` dedup
  (`ticksPerPosition` set, first-scheduled wins). Caught by advisor review, not the gate: the
  cactus fixture's own SAND fires both `onPlace` and `updateShape` for one placement (placing
  CACTUS on top is a neighbor change), staging two entries for the same position — silently
  masked because that position's below-block is never eligible to fall. Any future §2.5 mechanic
  that stages into a per-region queue from more than one vanilla call site needs the same guard.
- **A falling-block cascade cannot cross regions — do not build a cross-region probe for it.** A
  vertical stack's positions always share one `(x, z)`, hence one chunk, hence one region (chunk
  ownership: "a chunk is never split across regions"). This is a structural property, not an
  untested case — see DECISIONS.md session-61 entry. The real cross-region frontier for §2.5 is
  horizontal propagation (fluids/fire/redstone), where a neighbor update crosses a chunk boundary
  by construction.
- **A new patched MC file must be added to `patchedMcSourceSet`'s `java.include(...)` list in
  `build.gradle.kts`, or the patch silently never compiles in.** `FallingBlock.java` was edited
  and committed in `work/server` this session before this was caught — the patch would have been
  a no-op. Check this list whenever a new vanilla file gets its first patch.
- **Vanilla's own scheduled block ticks (`LevelTicks`/`ServerLevel.blockTicks`) are structurally
  inert in the replayDiff harness unless `ServerLevel.latticeShouldTickPosition` is in place.**
  The scenario chunk loads via `PLAYER_LOADING` with no `FLAG_SIMULATION`, and `blockTicks`'s
  predicate (`isPositionTickingWithEntitiesLoaded`) gates on that same entity-ticking set — always
  false here. This blocks *any* scheduled-tick mechanic from being replayDiff-validated, not just
  falling blocks. Don't remove this predicate override; it's a harness prerequisite for the rest
  of §2.5, gated to `-Dlattice.tickLimit` only (zero live-server behavior change).
- **A freshly host-spawned entity that conceptually existed earlier in the tick (per vanilla's own
  ordering) needs one manual `tickNonPassenger` call, or it permanently lags vanilla's physics by
  one tick.** `LatticeServer.applyFallingBlockFalls` calls this immediately after
  `FallingBlockEntity.fall(...)` — vanilla's `blockTicks.tick()` fires before that same tick's
  entity-tick pass, but Lattice's resolution happens after `coordinator.tick()` (after the
  harness's manual entity-tick pass already ran that tick). Any future mechanic that spawns an
  entity host-side, after `coordinator.tick()`, needs the same one-time catch-up tick.
- **A new `-Dlattice.*` scenario flag must be added to BOTH `-D`-forwarding allowlists, not just
  one.** `replayDiff`'s `scenarioArgs` builds the outer command line; `runServer`'s own `listOf(...)`
  (a separate list, same file) is what actually lets the flag reach the spawned server JVM. Missing
  the second one gives a fixture that "passes" vacuously — it never actually ran. This bit session
  58's first attempt at the lifecycle-ghost gate (see DECISIONS.md, session-58 entry).
- **`LatticeServer.reconcileEntityLifecycle(Set<Long> liveIds)` must sweep every region**, not just
  region 0 — mirrors the §2.1 step-3 cross-region lesson. Verified via a deliberate region-0-only
  swap-test under `-Dlattice.regions=2`: the gate genuinely fails if this is wrong.
- **`LatticeServer.RUNS_ECS_PIPELINE` is the single source of truth for "does this process run
  the `Commit` pipeline."** Don't hand-copy the `MOVEMENT_CARVED || AGE_CARVED || ...` OR chain
  again anywhere (MC patch or engine) — use the field. Anything that needs "is a `Commit`
  pipeline live" should check this, not a subset of the individual carve flags.
- **A `Commit.setBlock` write must be applied to every region's `blockSnapshots[]`, not just the
  staging region's.** `applyBlockWrites` does this now. Block state is logically global — more
  than one region can independently capture the same chunk (e.g. the static `entityId %
  numRegions` partition puts every region's entities in the same single-chunk oracle scenario).
  Reverting to "only the writer's snapshot" will silently break any gate with `numRegions > 1`
  once that region already owns the target section.
- **The full `replayDiff` matrix currently does NOT discriminate
  `RegionBlockSnapshot.adoptCapturedSection`'s clobber-guard (`putIfAbsent` vs `put`) on its own**
  — verified directly (swap test, both pass). This is expected, not a bug: every carved-mode block
  mutation is now fully `Commit`-native, so `Level` and every owned snapshot stay self-consistent
  at write time regardless of the re-sync policy. The clobber-guard is still unit-tested directly.
  Don't add a new "prove step 3 is load-bearing" scenario without a genuinely non-`Commit` `Level`
  mutation to discriminate against (see DECISIONS.md, session 57, for what would qualify).
- **Oracle items must stay within a chunk actually loaded to `FullChunkStatus.FULL`** — chunk 0 by
  default, plus chunk (0,1) under `-Dlattice.multiChunkScenario`. Verify FULL via
  `latticeVisibleChunkKeys()`; a ticket alone (especially a wider radius) does not guarantee it.
- **Don't bump `PLAYER_LOADING` ticket radius to load more chunks.** Replicate the two-step
  (ticket + synchronous `getChunk(...,FULL,true)`) per additional chunk instead.
- **A discriminator block/fixture must be verified load-bearing, not just "present."** Diff the
  carved output under a deliberate input swap (e.g. ICE↔GRASS_BLOCK) before trusting a new
  scenario fixture actually exercises the mechanism under test — see the (a) addendum.
- **`-Dlattice.dynamicSplitMerge` does NOT compose with `-Dlattice.spatialRegions`.**
  `regionForChunk` (static hash, `final numRegions`) and a live `SplitMergePolicy` have
  overlapping, uncoordinated authority over region assignment — the spatial auto-drive can throw
  ("unregistered region id") or silently undo a policy-driven topology change. Real unification is
  scoped-out future work, not a bug to route around.
- **`DYNAMIC_SPLIT_MERGE`'s merge/split now fire at ticks 26/27 (density-triggered), not 10/20.**
  If the oracle scenario's despawn timings ever change, `MERGE_LOW_THRESHOLD`/
  `SPLIT_HIGH_THRESHOLD` in `LatticeServer.java` may need re-deriving from fresh instrumented
  counts — don't hand-tune blindly, re-run the count-logging instrumentation described in
  DECISIONS.md.
- (still in force, sess. 54) `RegionCoordinator.MergeResolver` must stay genuinely global;
  `MergeCadence` gating is load-bearing; merge range is `|dx|,|dz|<0.75,|dy|<0.25` strict AABB;
  `MergeDissolved` is a marker not a direct `kill()`; no partial merge exists in
  `mergeWithNeighbours`.
- (still in force, sess. 53) `rebuildEntityRegionIndex()` after any policy-driven topology change;
  `DYNAMIC_SPLIT_MERGE` production path stays a null-policy no-op when absent; live policy assumes
  `numRegions=2`; PoC sweep hash must stay flat (`af101c41295ec22d`); `mergeRegion` MUST `kill()`
  migrated entities from the dissolved store; `ecs/` stays MC-free.
- (still in force, earlier) `vanillaTick.run()` before `coordinator.tick()`;
  `repartitionBySpatialChunk()` after `applyToMC`, before next `syncFromMC`;
  `seedPositionOnce`/`seedVelocityOnce` use `has()` guard; `syncEntity` stays unconditional; NEVER
  edit `VanillaStateHasher.java` to pass a gate.

## Remaining scope (honest)

- **Unify `regionForChunk` with live split/merge topology** — real future work identified session
  55 (not attempted): chunk ownership and dynamic policy currently have separate, uncoordinated
  authority over region assignment. No effort estimate yet; likely a multi-session redesign of how
  chunk-to-region ownership is computed once regions can dynamically split/merge.
- **Density split/merge honest-scope gap:** trigger is density-driven; split partition is still
  `entityId % 2` (no store/position access in `SplitMergePolicy.decide`).
- **`MergeSystem` honest-scope gaps** (unchanged from session 54): no `ItemEntity.target`
  modeling; "other" scanned in entity-id order not vanilla's spatial-index order.
- **B2 — GameRules freeze: DONE (62d).**
- **Deep §2 cleanse — sub-track table, see DECISIONS.md 2026-07-19 (session-57 entry) for full
  detail:**
  - **A — block storage ownership (§2.1): DONE.** Steps 1–3 all landed session 57 — engine-owned
    block storage no longer re-syncs already-owned sections from `Level`. Honest caveat: the
    integration gate matrix no longer discriminates the clobber-guard on its own (see "Critical
    invariants" above) — it's unit-tested directly instead.
  - **B — entity component ownership (§2.3):** effectively DONE for every currently-carved
    component (seed-once authority flip). Remaining gap is breadth, not architecture.
  - **C — entity lifecycle ownership: DONE for despawn reconciliation.** Landed session 58:
    `reconcileEntityLifecycle` kills any store entry MC no longer reports, every tick, every
    region. Honest scope: spawn-side is unchanged (still purely reactive — an entity is
    registered the first tick MC reports it; there is no independent engine-side spawn
    decision), and the three pre-existing explicit `kill()` call sites (`Despawn`,
    `MergeDissolved`, void y-bound) are untouched, now redundant-but-harmless duplicates of the
    general mechanism rather than refactored to use it.
  - **D — scheduled-tick / block-update queue cleanse (§2.5): first slice DONE (session 59); the
    single-region neighbor-update cascade DONE (session 61).**
    `FallingBlock`'s scheduled tick is genuinely Lattice-owned (`FallingBlockFxSystem` +
    `stageFallingBlockSchedule`/`applyFallingBlockFalls`), not just relocated — vanilla's own
    `LevelTicks` registration is suppressed under the carve flag. A harness prerequisite
    (`ServerLevel.latticeShouldTickPosition`) had to land first — see "Critical invariants."
    Session 60 probed the neighbor-update cascade (stacked falling blocks) and found it genuinely
    failing; session 61 closed it with a same-tick fixpoint pass in `FallingBlockFxSystem` plus a
    second dedup guard in `stageFallingBlockSchedule` (see DECISIONS.md session-61 entry for the
    two-bug trace). `-Dlattice.fallingStackScenario` now PASSES 30/30 and is a must-pass gate.
    Honest scope, still genuinely open: eligibility narrowed to "air below" (fire/liquid/
    replaceable unmodeled); no cross-region firing-order proof for the *original* single-block
    slice (de-scoped — Phase 6 already proved that generic property); a cross-region
    falling-block *cascade* is structurally unreachable, not open work (vertical stacks always
    share one chunk/region — see session-61 entry); real vanilla block-mutators beyond falling
    blocks (explosions, growth, fluids, fire, redstone, pistons) are untouched — these are
    horizontal-propagation mechanics where neighbor updates genuinely cross chunk boundaries, and
    that's the actual remaining "redstone wall" plus the real cross-region frontier for §2.5.
  - **D (cont.) — fluids: water DONE (session 62).** Honest scope: lava still drains in vanilla
    (water/lava interleaving within a tick and the shared 65536 budget are not reproduced when
    both are present); ticks loaded from saved chunks (`addContainer`) bypass the intercept;
    overworld only; modelled states are air, water and inert full blocks — anything else falls
    back per component. Fire, redstone, pistons still untouched.
  - **D — CLOSED (session 62b):** all scheduled ticks + block events engine-owned; see top.
  - **E — lighting (§2.4): DONE as oracle gate (62c).** Event bus (§2.8): with the mod loader. Registries (§2.7) already closed.
    Advisor's read this session: event bus is mod-facing API surface with no vanilla baseline to
    diff against — it only means something once mods exist, so it belongs next to the mod loader,
    not in this diff-against-vanilla cleanse phase. Lighting needs a hasher extension first
    (nothing entity-visible currently depends on light under the no-mob-spawn preconditions).

## Next steps

**D's vertical-cascade case is closed (session 61).** What's left of D is exclusively
horizontal-propagation mechanics — fluids, fire, redstone, pistons — where a neighbor update
crosses chunk (and therefore potentially region) boundaries by construction, unlike the
always-intra-region vertical falling-block cascade. This is a genuine fork, not a routing choice —
surface it rather than picking silently:

0. **Session 62: fluids (water) done.** Next D candidates: lava (same resolver, different
   constants + water/lava interaction), then fire/redstone/pistons — or argue them out of scope.
1. **(Superseded by 0) Pick the next D mechanic (fluids is the natural next candidate — simplest horizontal
   propagation, and the first case where cross-region neighbor-update actually needs a design,
   not just a probe).** Write the 4b.0 oracle first: a fixture with two adjacent chunks in
   different regions where a fluid spread would cross the boundary. This is the first genuinely
   open cross-region propagation question in §2.5 — session 60/61's falling-block work resolved
   the vertical case but never needed to touch cross-region because it couldn't occur there.
2. **Pivot to sub-track E** — lighting needs a hasher extension first (nothing entity-visible
   currently depends on light); event bus is mod-facing API with no vanilla baseline to diff
   against, so advisor's read is it belongs next to the mod loader, not this phase. Neither has an
   obvious small first slice either — scope one deliberately before starting.
3. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists; sub-
   track D's remaining scope doesn't block it.
4. (Unscheduled, no estimate) Unify `regionForChunk` with live split/merge topology, if ever
   needed — not currently blocking anything.

## Remaining effort estimate

Deep cleanse (rest of D + E): 5–11 · mod loader: 5–10.
**~5–12 sessions to "done"** (62b: D closed; E-lighting is a gate, event bus folds into the mod loader)
(was ~9–20) (session 62: water carve closed one D mechanic). (Sub-tracks A — block storage — and C — entity lifecycle
reconciliation — are fully closed, sessions 57 and 58; D now has one real mechanic fully landed
including its intra-region cascade, sessions 59+61, with the harness-level LevelTicks blocker
cleared and the falling-block case closed for good. Remaining D scope is horizontal-propagation
mechanics — fluids/fire/redstone/pistons — which is where cross-region neighbor-update actually
becomes a live design question for the first time.)
