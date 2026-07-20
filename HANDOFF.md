# HANDOFF — session 58 (2026-07-19)

**State: COMMITTED and GREEN.** 192 tests, full 15-gate replayDiff matrix PASS (the session-57
thirteen plus two new lifecycle gates this session). Branch `feat/block-writes-spatial-regions`.
Landed §2 sub-track C (entity lifecycle reconciliation — `LatticeServer.reconcileEntityLifecycle`):
an entity MC stops reporting (player pickup, fire death, projectile impact, any vanilla mechanic
Lattice doesn't model) is now `kill()`ed from every region's `ComponentStore` the very next
`syncFromMC`, instead of lingering forever and corrupting systems that scan a region's full store
(e.g. `MergeSystem.resolve`). Full writeup: DECISIONS.md, 2026-07-19 (session-58 entry, top of
file). User context this session: asked for the project's honest trajectory toward a mod loader
(zero mod-loader code after 7 weeks/109 commits) and explicitly chose to keep cleansing rather than
start the mod loader early — advisor picked sub-track C over D as the contained, well-scoped next
increment.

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

Carried forward from session 55 (all still hold) **plus new ones from sessions 57-58:**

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
- **B2 — GameRules freeze:** deferred until `HealthSystem` needs `MOB_GRIEFING`. 1 session.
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
  - **D — scheduled-tick / block-update queue cleanse (§2.5):** generic mechanism (region-owned
    queue, phase-drained via `BLOCK_FX`, position-deterministic firing, partition hook) already
    built and proven in "Phase 6" (`3b2ef1e`/`bd9c44a`/`928d1fb`, well before session 55). What's
    missing is real vanilla block-mutators (explosions, growth, fluids, fire, redstone, pistons)
    ported onto that existing machinery — this is genuinely open, multi-session work; nothing
    currently depends on it being done next (A no longer does, now that it's closed).
  - **E — lighting (§2.4), event bus (§2.8):** NOT STARTED. Registries (§2.7) already closed.

## Next steps

1. **Deep §2 cleanse, sub-track D or E** — D (real vanilla mechanics on the existing §2.5 queue)
   or E (lighting, event bus) are the two remaining open tracks; no dependency ordering between
   them. Write the 4b.0 fail-first oracle test first, before choosing between them or starting
   the mechanism. D is explicitly the larger, more open-ended one (porting whole vanilla
   subsystems — redstone, fluids, fire, pistons — deterministically); don't default into it
   without deliberately scoping a first slice, per the lesson from choosing C over D this session.
2. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists.
3. (Unscheduled, no estimate) Unify `regionForChunk` with live split/merge topology, if ever
   needed — not currently blocking anything.

## Remaining effort estimate

Deep cleanse (D + E): 7–13 · mod loader: 5–10.
**~12–23 sessions to "done."** (Sub-tracks A — block storage — and C — entity lifecycle
reconciliation — are now fully closed, sessions 57 and 58 respectively.)
