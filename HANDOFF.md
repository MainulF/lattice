# HANDOFF — session 55 (2026-07-12)

**State: COMMITTED and GREEN.** 187 tests, all eleven replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Continued autonomously from session 54's stated next
step ("fuller split/merge policy + multi-chunk oracle") under the user's standing instruction to
work until the entire project is done, checking in at natural milestones. Both halves of that
roadmap item are now closed.

## What landed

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

## Gate results (full matrix — all PASS 30/30)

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

Carried forward from session 54 (all still hold) **plus new ones from this session:**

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

- **Unify `regionForChunk` with live split/merge topology** — real future work identified this
  session (not attempted): chunk ownership and dynamic policy currently have separate,
  uncoordinated authority over region assignment. No effort estimate yet; likely a multi-session
  redesign of how chunk-to-region ownership is computed once regions can dynamically split/merge.
- **Density split/merge honest-scope gap:** trigger is density-driven; split partition is still
  `entityId % 2` (no store/position access in `SplitMergePolicy.decide`).
- **`MergeSystem` honest-scope gaps** (unchanged from session 54): no `ItemEntity.target`
  modeling; "other" scanned in entity-id order not vanilla's spatial-index order.
- **B2 — GameRules freeze:** deferred until `HealthSystem` needs `MOB_GRIEFING`. 1 session.
- **Deep §2 cleanse:** dissolve `Level`, real entity SoA columns from MC, `PalettedContainer` per
  region fully owned. Hard: 10–20 sessions.

## Next steps

1. **Deep §2 cleanse** — Level dissolution, real SoA columns. Hard: 10–20 sessions.
2. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists.
3. (Unscheduled, no estimate) Unify `regionForChunk` with live split/merge topology, if ever
   needed — not currently blocking anything.

## Remaining effort estimate

Deep cleanse: 10–20 · mod loader: 5–10.
**~15–30 sessions to "done."** ("Fuller split/merge policy + multi-chunk oracle" — both increments
(a) and (b) — is now fully closed.)
