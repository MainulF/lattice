# HANDOFF — session 54 (2026-07-11)

**State: COMMITTED and GREEN.** 177 tests, all nine replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Picked up an uncommitted, mid-flight B1 scaffold
from session start (flag + oracle-first red test, no mechanism), redirected the design after an
advisor review found the originally-planned shape structurally couldn't pass both gates, and
landed the real mechanism this session.

## What landed

### PocBenchmark sweep config reproducible via flags

`CORE_COUNTS`/`REGIONS`/multi-region `(coordA,schedB)` pairs now parse from
`-Dlattice.pocCoreCounts`/`-Dlattice.pocRegions`/`-Dlattice.pocMultiRegionConfigs` (fallback =
the original hardcoded values, so no-flags behaviour is unchanged). The session-53 wider sweep
required editing `PocBenchmark.java` and recompiling; now it's a command line. Smoke-tested with
a reduced sweep — see DECISIONS.md.

### B1 MergeSystem — global same-tick resolver (not the cross-region message bus HANDOFF #53 envisioned)

Full writeup: DECISIONS.md, 2026-07-11 entry. Summary:

- Session started mid-flight: `MERGE_CARVED` flag, build.gradle.kts forwarding, a live
  `mergeScenario` spawn in `work/server`, and an intentionally-red unit oracle (`merge4b9`, an
  intra-region-only stub) were already uncommitted from a prior session — no mechanism existed.
- **Advisor review before implementing found the planned "MergeCandidate message bus" shape
  cannot work at all**: vanilla `mergeWithNeighbours()` merges same-tick; the live gate is
  single-region and needs same-tick parity; the unit 4b.9 oracle needs cross-regional to match
  co-regional (§1.6); but cross-region communication is one-tick-latency by design (2026-06-02
  entity-message decision) — a per-region system cannot be same-tick in both cases at once.
- **Fix: `RegionCoordinator.MergeResolver`**, a new hook structurally identical to
  `SplitMergePolicy` — global, non-region-scoped, consulted once per tick with direct access to
  every region's store. §1.6 holds by construction (not by matching latencies), because the
  resolver isn't partitioned in the first place.
- **`MergeSystem`** (the concrete resolver) faithfully ports vanilla's
  `mergeWithNeighbours`/`tryToMerge`/`areMergable`, including a `MergeCadence` component that
  reproduces vanilla's exact merge *timing* (`tickCount % rate` gate, rate 2 on a crossed block
  boundary else 40) — empirically load-bearing, confirmed by discriminator (see DECISIONS.md).
- Vanilla's real equal-count tie-break ("other" always absorbs "this") was reverse-engineered
  empirically (`-Dlattice.hashVerbose=true` against pure vanilla), not assumed from source
  reading alone — DECISIONS.md has the exact trace.
- A first draft modeled vanilla's `merge(to, from, 64)` partial-fill cap; a new unit test written
  to exercise it failed (`expected 64, got 60`), which is what revealed the cap is unreachable in
  practice (the `areMergable` gate upstream already forces full-or-nothing). Dead code removed,
  test converted to assert the real boundary (combined > max → no merge at all).
- **Second advisor-review finding, same session:** the initial merge-range check used the
  `inflate(0.5,0.0,0.5)` amount directly as a centre-distance threshold (`|dx|,|dz|<=0.5,
  |dy|<=0.0`) instead of vanilla's actual strict AABB overlap against the *neighbour's own* box.
  For two `EntityType.ITEM` boxes (0.25×0.25), the real threshold is `|dx|,|dz| < 0.75`, `|dy| <
  0.25`. Widened the merge scenario to 0.6 blocks apart (discriminates the gap — confirmed RED
  before the fix, GREEN after) and corrected `MergeSystem`'s constants. See DECISIONS.md addendum.

## Gate results (full matrix — all PASS 30/30, lead re-verified)

| Command | Result |
|---|---|
| `./gradlew test` | 177 tests GREEN (173 + 4 new/rewritten merge oracles) |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` | PASS 30/30 (new) |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (new — live §1.6 proof) |
| `./gradlew replayDiff` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

Discriminator: forcing `MergeCadence`'s scan-eligibility check to always return `true` turns the
merge gate RED at tick 1 (merges one tick early); restoring the real `tickCount % rate` gate
turns it GREEN.

## Critical invariants (do not break)

Carried forward from session 53 (all still hold) **plus new ones from this session:**

- **`RegionCoordinator.MergeResolver` must stay genuinely global — never give an implementation
  only one region's store.** That would silently reintroduce the same-tick-vs-next-tick
  contradiction the whole redesign exists to avoid. See DECISIONS.md Context section for the
  full argument if this needs re-deriving.
- **`MergeCadence` gating is load-bearing, not cosmetic** — empirically confirmed by discriminator
  (see above). Do not remove or bypass it as a "simplification."
- **Merge range is `|dx|,|dz| < 0.75`, `|dy| < 0.25` (strict), not the raw `0.5`/`0.0` inflate
  amount.** It's a strict AABB overlap against the neighbour's own box, not a centre distance —
  see `MergeSystem.MERGE_RANGE_XZ`/`MERGE_RANGE_Y`. Don't "simplify" back to the inflate amount.
- **`MergeDissolved` is a marker, not a direct `ComponentStore.kill()`.** `MergeSystem` runs
  outside any commit protocol and could kill directly, but must not: `LatticeServer.applyToMC`
  needs the marker present to know which MC entity to discard.
- **No partial merge exists in `mergeWithNeighbours`.** Don't reintroduce delta-capping logic —
  the `areMergable` gate already forces full-or-nothing; a partial-fill branch is dead code (this
  was discovered, not assumed — see `merge4b11`'s history in DECISIONS.md).
- (still in force, sess. 53) `rebuildEntityRegionIndex()` after any policy-driven topology change;
  `DYNAMIC_SPLIT_MERGE` production path stays a null-policy no-op when absent; live policy assumes
  `numRegions=2`; PoC sweep hash must stay flat (`af101c41295ec22d`); `mergeRegion` MUST `kill()`
  migrated entities from the dissolved store; `ecs/` stays MC-free.
- (still in force, earlier) `vanillaTick.run()` before `coordinator.tick()`;
  `repartitionBySpatialChunk()` after `applyToMC`, before next `syncFromMC`; all oracle fixtures
  in chunk 0 (x=0..15); `seedPositionOnce`/`seedVelocityOnce` use `has()` guard; `syncEntity` stays
  unconditional; NEVER edit `VanillaStateHasher.java` to pass a gate.

## Remaining scope (honest)

- **`MergeSystem` honest-scope gaps:** doesn't model `ItemEntity.target` (thrower identity — two
  items thrown by different players would incorrectly merge); "other" is scanned in entity-id
  order, not vanilla's live spatial-index order (validated for the two-item live oracle only — a
  3+-candidate tick is unproven bit-identical to vanilla).
- **B2 — GameRules freeze:** deferred until `HealthSystem` needs `MOB_GRIEFING`. 1 session.
- **Fuller split/merge policy + multi-chunk oracle** — lift the single-loaded-chunk constraint so
  a chunk-density-driven policy can be gated. 1–2 sessions.
- **Deep §2 cleanse:** dissolve `Level`, real entity SoA columns from MC, `PalettedContainer` per
  region fully owned (no MC chunk-read fallback). Hard: 10–20 sessions.

## Next steps

1. **Fuller split/merge policy + multi-chunk oracle** — 1–2 sessions.
2. **Deep §2 cleanse** — Level dissolution, real SoA columns. Hard: 10–20 sessions.
3. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists.

## Remaining effort estimate

Fuller policy+oracle: 1–2 · deep cleanse: 10–20 · mod loader: 5–10.
**~16–32 sessions to "done."** (B1 MergeSystem, previously estimated 2–3 sessions, and
PocBenchmark flags, previously estimated <1 session, both closed this session.)
