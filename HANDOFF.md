# HANDOFF — session 52 (2026-06-13)

**State: COMMITTED and GREEN.** 172 tests, all six replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Five commits landed this session
(orchestrated: a `charts` agent + a `split-merge` agent on Sonnet; lead reviewed every
diff against §1.6 and re-verified gates before each commit).

## Commits this session

- `f5fa7b2` — docs: PoC thesis charts — MSPT-vs-cores + flat-hash-vs-cores (§5)
- `7783d76` — feat: dynamic split/merge — mergeRegion + SplitMergePolicy hook (oracle-first)
- `afcd617` — docs: DECISIONS.md — dynamic split/merge ADR
- `81798e2` — feat: close policy-driven merge inbox §1.6 gap (oracle-first)
- (docs: this HANDOFF + DECISIONS closure note)

## What landed

### 1. PoC thesis charts (commit f5fa7b2)

`tools/plot_poc.py` reads `docs/poc/*.csv` and renders the two design-§5 curves:
the MSPT speedup curve (1.43× single-region, 3.50× multi-region) and the **flat
world-state-hash line** (`af101c41295ec22d` identical across all core counts) — speedup
with provably zero behaviour change. Outputs `mspt-vs-cores.png`, `hash-vs-cores.png`,
`poc-summary.png` + `docs/poc/README.md`. Script asserts hash-flatness and fails loudly on
divergence. Additive only; no source/build changes. Regenerate: `python3 tools/plot_poc.py`
(needs matplotlib + Pillow).

### 2. Dynamic split/merge mechanism (commit 7783d76)

`RegionCoordinator` gains the dynamic-topology mechanism on top of the existing static spatial
assignment:
- **`mergeRegion(dissolvedId, survivingId)`** — migrates entities+components to the surviving
  store via the same `allComponentsOf`+`spawn` path as `splitRegion`, kills them from the
  dissolved store, deregisters the dissolved region.
- **`SplitMergeDecision`** (sealed: `Split` | `Merge`) + **`SplitMergePolicy`**
  (`@FunctionalInterface`, `decide(Map<regionId,count>) -> List<decision>`) +
  **`setSplitMergePolicy`** — the mod-facing trigger hook. Mechanism in engine, policy is caller's.
- **`tick()` step 7** — after message routing, if a policy is installed: build a count snapshot,
  call the policy, execute decisions in policy-returned order on the calling thread (serial,
  deterministic). **Production path is a null-policy no-op**, which is why all 6 replayDiff gates
  are unaffected by construction.
- Oracles (3): `merge4b5…hashFlatAcrossNeverMergedAndStaticOne` (§1.6 merge invariant, per-tick
  hash flat over 40 ticks with a cross-region message in flight + liveness),
  `mergeRegion_migratesEntityDataAndDeregistersSource`, `dynamicTrigger4b6_splitPolicyFiresAndHashFlat`.

### 3. Policy-driven merge inbox §1.6 gap closed (commit 81798e2)

The policy-driven Merge dispatch (step 7) now migrates the dissolved region's pending inbox to the
surviving region (`surviving.deliverMessages(dissolved.takePendingInbox())`) **before** `mergeRegion`
deregisters it. Without this, a region-addressed message routed to the dissolved region's inbox in
step 5 (same tick as the merge) was silently lost → §1.6 divergence one tick after the merge.
`mergeRegion`'s direct-call contract is unchanged (caller-responsible, symmetric with `splitRegion`);
the engine fulfils that responsibility only on the policy path where it IS the caller. The `Split`
dispatch needs no migration (fresh region, empty inbox). Oracle:
`policyMerge4b7_inboxMigratedOnPolicyDrivenMerge_hashFlat` (failed-first
`f3255ed3…` vs `2c0cf42f…` at tick K+1; now green).

## Gate results (full matrix — all PASS 30/30)

| Command | Result |
|---|---|
| `./gradlew test` | 172 tests GREEN |
| `./gradlew replayDiff` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

(`spatialRegions+regions=4/schedCores=4` independently re-verified by lead after each of commits
7783d76 and 81798e2.)

## Critical invariants (do not break)

Carried forward from session 51 (all still hold) **plus new ones from this session:**

- **`mergeRegion` MUST `kill()` migrated entities from the dissolved store.** Omitting it leaves
  them double-counted by `WorldStateHasher` → §1.6 divergence. The merge4b5 oracle catches this.
- **Production path stays a null-policy no-op.** `tick()` step 7 is skipped when no
  `SplitMergePolicy` is installed; this is what keeps the 6 replayDiff gates unaffected.
- **Policy-driven Merge migrates the dissolved inbox in step 7, BEFORE `mergeRegion`.** The 4b7
  oracle catches regressions. Do not "simplify" by moving it after the deregistration.
- **`mergeRegion` direct-call contract is caller-responsible for inbox migration** (symmetric with
  `splitRegion`). Do not make `mergeRegion` migrate the inbox itself — it would diverge from
  `splitRegion` and from what the merge4b5 manual-merge harness documents.
- **`ecs/` stays MC-free** — `RegionCoordinator` changes use only JDK collections / sealed
  interface / records / `LongPredicate`. No MC types.
- (still in force) `vanillaTick.run()` before `coordinator.tick()`; `repartitionBySpatialChunk()`
  after `applyToMC`, before next `syncFromMC`; all oracle fixtures in chunk 0 (x=0..15);
  `latticeVisibleChunkKeys()` filters to `FullChunkStatus.FULL`; `seedPositionOnce`/`seedVelocityOnce`
  use `has()` guard; `syncEntity` stays unconditional; NEVER edit `VanillaStateHasher.java` to pass a gate.

## Remaining scope (honest)

- **No production `SplitMergePolicy` wired into `LatticeServer`.** The hook + mechanism exist and are
  unit-gated, but no live threshold drives split/merge on the real server, and there is **no live
  replayDiff gate** exercising a mid-replay topology change. This is the natural next increment:
  wire a deterministic policy behind a flag (e.g. `-Dlattice.dynamicSplitMerge`) and add a live gate
  asserting bit-identity to vanilla across a policy-driven split+merge. NOTE: the carved oracle keeps
  all entities in chunk 0 (single loaded chunk), so a live policy must split by an entityId predicate
  (synthetic second region), not by chunk, to actually exercise the path. 1–2 sessions.
- **B1 — mergeWithNeighbours:** `ItemEntity.tick()` calls `mergeWithNeighbours()` (a live Level
  `getEntitiesOfClass` scan) when `isMergable()`. Needs a MergeSystem + MergeCandidate cross-region
  message bus + its own oracle before any code change. Touches the `work/server/` patch set
  (rebuildPatches). 2–3 sessions.
- **B2 — GameRules freeze:** deferred until `HealthSystem` needs `MOB_GRIEFING` as a frozen registry
  input. 1 session when triggered.
- **Deep §2 cleanse:** dissolve `Level`, real entity SoA columns from MC, `PalettedContainer` per
  region fully owned (no MC chunk-read fallback). Hard: 10–20 sessions.
- **Full Folia split/merge geometry:** ticking-region growth limits, perimeter buffer,
  no-begin-adjacent, forced eventual merge. Not started — this session did the result-invariance
  mechanism, not the scheduling-safety geometry.

## Next steps

1. **Wire a production `SplitMergePolicy` + live `-Dlattice.dynamicSplitMerge` replayDiff gate** —
   elevate dynamic split/merge from unit-gated to live-oracle-gated. Highest thesis value; matches
   "DeterminismHarness is the gate at every milestone." 1–2 sessions.
2. **B1 MergeSystem** — MergeCandidate cross-region message bus + oracle. 2–3 sessions.
3. **Region-count sweep data + extend charts** — `tools/plot_poc.py` is ready; feed it a wider sweep
   from `runBenchmark`/replayDiff at varying region counts. Cheap: 1 session.
4. **Deep §2 cleanse** — Level dissolution, real SoA columns. Hard: 10–20 sessions.

## Remaining effort estimate

Live policy+gate: 1–2 · B1 MergeSystem: 2–3 · sweep+charts: 1 · deep cleanse: 10–20 · mod loader: 5–10.
**~19–36 sessions to "done."**
