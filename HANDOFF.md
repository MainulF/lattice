# HANDOFF — session 53 (2026-06-13)

**State: COMMITTED and GREEN.** 173 tests, all seven replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Three commits landed this session
(orchestrated agent-team: a `split-merge` agent + a `sweep-charts` agent on Sonnet;
lead re-verified every gate and reviewed each diff against §1.6 before committing —
agents reported, did not commit).

## Commits this session

- `71b959f` — feat: live dynamic split/merge gate — production `SplitMergePolicy` behind
  `-Dlattice.dynamicSplitMerge` (oracle-first)
- `e946ccb` — docs: wider PoC region-count sweep — flat-hash line across 21 configs (§5)
- (docs: this HANDOFF + DECISIONS ADR + `.gitignore` logs/)

## What landed

### 1. Live dynamic split/merge gate (commit 71b959f) — HANDOFF #1, highest thesis value

Dynamic split/merge is now **live-oracle-gated**, not just unit-gated:
- **`LatticeServer.DYNAMIC_SPLIT_MERGE`** (`-Dlattice.dynamicSplitMerge`) — when set AND
  `numRegions >= 2`, installs a deterministic production `SplitMergePolicy`: **merge** region
  1→0 after tick 10, **re-split** odd-id entities back into region 1 after tick 20. Decisions
  are a pure function of `(dynamicPolicyTick, fired-flags, counts)` on the GlobalTickThread.
- **`rebuildEntityRegionIndex()`** runs in `tick()` after `coordinator.tick()` when a topology
  change fired (`indexRebuildNeeded`), so `syncFromMC` routes correctly next tick. Mirrors the
  `repartitionByPosition` rebuild. `regionFor(id)=entityRegionIndex.getOrDefault(id, id%N)`, so
  the rebuild is load-bearing.
- **Production path stays a null-policy no-op when the flag is absent** — `tick()` step 7 is
  skipped, so the 6 pre-existing gates are unaffected by construction.
- **4b.8 oracle** (`RegionCoordinatorTest` §15) — merge+resplit hash-flat vs static 2-region
  baseline; catches entity data-loss/double-count, distinct from the 4b.7 inbox oracle.

### 2. Wider PoC region-count sweep (commit e946ccb) — HANDOFF #3

- `poc-singleregion.csv` 4→8 rows (cores 1,2,3,4,6,8,12,16); `poc-multiregion.csv` 5→13 rows
  (coordA×schedB to axb=16). Collected on the Ryzen 7 5700G (8C/16T).
- **Flat hash `af101c41295ec22d` across all 21 rows** — the reproducible thesis invariant.
  Peak speedups: 1.62× single-region (cores=8; Amdahl ceiling + commit serial-floor regression
  past 8 visible), 3.58× multi-region (coordA=4, schedB=2). MSPT figures are run-variable; the
  flat hash is the load-bearing measurement.
- PNGs + `docs/poc/README.md` regenerated via `python3 tools/plot_poc.py` (unchanged; asserts
  hash-flatness).

## Gate results (full matrix — all PASS 30/30, lead re-verified)

| Command | Result |
|---|---|
| `./gradlew test` | 173 tests GREEN |
| `./gradlew replayDiff` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 (new) |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 (agent-run sess. 52) |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 (agent-run sess. 52) |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (agent-run sess. 52) |

Discriminator: removing `mergeRegion`'s `kill()` turns the new gate RED at tick 11, GREEN when
restored — the live gate bites exactly the §1.6 invariant it protects.

## Critical invariants (do not break)

Carried forward from session 52 (all still hold) **plus new ones from this session:**

- **`rebuildEntityRegionIndex()` MUST run after any policy-driven topology change, before the
  next `syncFromMC`.** The `indexRebuildNeeded` flag in `tick()` is the mechanism; without it
  `syncFromMC` routes by stale `id % numRegions` and diverges.
- **`DYNAMIC_SPLIT_MERGE` production path stays a null-policy no-op when the flag is absent.**
  This is what keeps the 6 pre-existing gates unaffected.
- **The live policy assumes `numRegions=2`** (merge 1→0, then re-split). `regions=4
  -Dlattice.dynamicSplitMerge=true` is a no-op — known limitation, not a bug.
- **PoC sweep `hash` column must stay flat (`af101c41295ec22d`).** Any divergence is a
  determinism regression, not a data-entry fix.
- (still in force, sess. 52) `mergeRegion` MUST `kill()` migrated entities from the dissolved
  store; policy-driven Merge migrates the dissolved inbox in step 7 BEFORE `mergeRegion`;
  `mergeRegion` direct-call contract is caller-responsible for inbox migration; `ecs/` stays
  MC-free.
- (still in force, earlier) `vanillaTick.run()` before `coordinator.tick()`;
  `repartitionBySpatialChunk()` after `applyToMC`, before next `syncFromMC`; all oracle
  fixtures in chunk 0 (x=0..15); `latticeVisibleChunkKeys()` filters to `FullChunkStatus.FULL`;
  `seedPositionOnce`/`seedVelocityOnce` use `has()` guard; `syncEntity` stays unconditional;
  NEVER edit `VanillaStateHasher.java` to pass a gate.

## Remaining scope (honest)

- **Live policy is `numRegions=2`-only and entityId-predicate-driven.** A fuller production
  policy (chunk-density driven, N-region split/merge) needs a multi-chunk carved oracle first
  (the single-loaded-chunk constraint blocks chunk-based triggers today). The §1.6
  result-invariance is now live-proven; the Folia scheduling-safety geometry (growth limits,
  perimeter buffer, no-begin-adjacent, forced eventual merge) is still not started.
- **PoC sweep provenance:** the wider sweep was collected via PocBenchmark's package-private
  configurations; exact ms are run-variable. Reproducible-from-flags sweep would need
  PocBenchmark to accept `-Dlattice.regions/coordCores/schedCores` (small src/main task).
- **B1 — mergeWithNeighbours:** `ItemEntity.tick()` calls `mergeWithNeighbours()` (live Level
  `getEntitiesOfClass` scan) when `isMergable()`. Needs a MergeSystem + MergeCandidate
  cross-region message bus + its own oracle before any code change. Touches the `work/server/`
  patch set (rebuildPatches). 2–3 sessions.
- **B2 — GameRules freeze:** deferred until `HealthSystem` needs `MOB_GRIEFING`. 1 session.
- **Deep §2 cleanse:** dissolve `Level`, real entity SoA columns from MC, `PalettedContainer`
  per region fully owned (no MC chunk-read fallback). Hard: 10–20 sessions.

## Next steps

1. **B1 MergeSystem** — MergeCandidate cross-region message bus + oracle. Touches the
   `work/server/` patch set. 2–3 sessions. (Now the highest remaining item with a clear shape.)
2. **PocBenchmark flag support** — accept region/core counts via `-Dlattice.*` so the §5 sweep
   is reproducible from the repo (currently configs are hardcoded). Cheap: <1 session.
3. **Fuller split/merge policy + multi-chunk oracle** — lift the single-loaded-chunk constraint
   so a chunk-density-driven policy can be gated. 1–2 sessions.
4. **Deep §2 cleanse** — Level dissolution, real SoA columns. Hard: 10–20 sessions.

## Remaining effort estimate

B1 MergeSystem: 2–3 · PocBenchmark flags: <1 · fuller policy+oracle: 1–2 · deep cleanse: 10–20
· mod loader: 5–10. **~18–35 sessions to "done."**
