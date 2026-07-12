# HANDOFF — session 55 (2026-07-12)

**State: COMMITTED and GREEN.** 177 tests, all eleven replayDiff gates PASS 30/30.
Branch `feat/block-writes-spatial-regions`. Continued autonomously from session 54's stated next
step ("fuller split/merge policy + multi-chunk oracle") under the user's standing instruction to
work until the entire project is done, checking in at natural milestones.

## What landed

### Multi-chunk oracle (increment a of "fuller split/merge policy + multi-chunk oracle")

Full writeup: DECISIONS.md, 2026-07-12 entry. Summary:

- The single-loaded-chunk constraint (every oracle fixture confined to chunk 0, a CLAUDE.md
  invariant) is lifted via `-Dlattice.multiChunkScenario`: loads a second chunk at
  `(spawnChunk.x(), spawnChunk.z()+1)` using the same synchronous ticket+FULL-wait pattern the
  spawn chunk already uses, verifies FULL status via `latticeVisibleChunkKeys()` (logged, not
  assumed), and spawns a moving ICE-friction item in it.
- **Advisor review before implementing** flagged that bumping the `PLAYER_LOADING` ticket radius
  (the naive approach) loads an interior chunk FULL but an outer ring sub-FULL — silently dropped
  by the existing item-4 FULL-filter — so the fix replicates the working single-chunk pattern per
  additional chunk instead.
- The second chunk is the *north* neighbour, not east — checked via an offline `regionForChunk`
  hash calc so that at `numRegions=4` (the standard multi-region gate) it lands in a **different**
  region (2) than the spawn chunk (0), making the regions=4 gate a genuine cross-chunk-region
  proof, not a same-region coincidence.
- **Scoped deliberately**: this increment proves multi-chunk loading + block-snapshot capture
  generalizes, using the *existing* static `regionForChunk` hash partition — no new
  `SplitMergePolicy` yet. Per advisor: build that as a separate, second commit on top of this one
  so a chunk-loading surprise doesn't block a clean checkpoint.
- **A second advisor pass caught that the first commit's discriminator was inert**: `FULL=true`
  proves the chunk loaded, not that the friction-block-capture path was actually exercised.
  Checked directly (swap ICE→GRASS_BLOCK, diff the carved hash sequence) — byte-identical, in
  both vanilla and carved, meaning the item never queried that block at all (it moves off the
  single placed column before its first friction sample). Fixed by widening to a 5-column strip
  (patch 0030); re-verified the swap now genuinely changes the carved hash sequence, then restored
  ICE and re-confirmed both multi-chunk gates GREEN. See DECISIONS.md addendum — this is now a
  named discipline: `FullChunkStatus.FULL`/"entity present" checks prove a fixture loaded, not
  that the mechanism under test is load-bearing; always diff the carved output under an input swap.
- `src/` (engine code) untouched — 177 tests unaffected. Only `work/server` (patches 0029, 0030),
  `build.gradle.kts`, and `CLAUDE.md`'s invariant changed.

## Gate results (full matrix — all PASS 30/30)

| Command | Result |
|---|---|
| `./gradlew test` | 177 tests GREEN (unchanged) |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true` | PASS 30/30 (new) |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (new — cross-chunk-region proof) |
| `./gradlew replayDiff` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

Both multi-chunk logs show `[Lattice] multi-chunk scenario: second chunk [0, 1] FULL=true` and
matching `spawned=14 visible=13` — the FULL-load path ran for real, not vacuously skipped.

## Critical invariants (do not break)

Carried forward from session 54 (all still hold) **plus new ones from this session:**

- **Oracle items must stay within a chunk actually loaded to `FullChunkStatus.FULL`** — chunk 0 by
  default, plus chunk (0,1) under `-Dlattice.multiChunkScenario`. Verify FULL via
  `latticeVisibleChunkKeys()`; a ticket alone (especially a wider radius) does not guarantee it —
  see CLAUDE.md and the DECISIONS.md entry for why.
- **Don't bump `PLAYER_LOADING` ticket radius to load more chunks.** Replicate the two-step
  (ticket + synchronous `getChunk(...,FULL,true)`) per additional chunk instead — a wider radius
  loads an outer ring at sub-FULL status that silently fails capture.
- (still in force, sess. 54) `RegionCoordinator.MergeResolver` must stay genuinely global;
  `MergeCadence` gating is load-bearing; merge range is `|dx|,|dz|<0.75,|dy|<0.25` strict AABB, not
  the raw inflate amount; `MergeDissolved` is a marker not a direct `kill()`; no partial merge
  exists in `mergeWithNeighbours`.
- (still in force, sess. 53) `rebuildEntityRegionIndex()` after any policy-driven topology change;
  `DYNAMIC_SPLIT_MERGE` production path stays a null-policy no-op when absent; live policy assumes
  `numRegions=2`; PoC sweep hash must stay flat (`af101c41295ec22d`); `mergeRegion` MUST `kill()`
  migrated entities from the dissolved store; `ecs/` stays MC-free.
- (still in force, earlier) `vanillaTick.run()` before `coordinator.tick()`;
  `repartitionBySpatialChunk()` after `applyToMC`, before next `syncFromMC`;
  `seedPositionOnce`/`seedVelocityOnce` use `has()` guard; `syncEntity` stays unconditional; NEVER
  edit `VanillaStateHasher.java` to pass a gate.

## Remaining scope (honest)

- **Fuller split/merge policy (increment b)** — a genuinely chunk-density-driven
  `SplitMergePolicy` (trigger off observed region entity counts crossing high/low thresholds,
  replacing the current scripted tick-10/tick-20 demo), gated live at both 1 and N regions.
  `SplitMergePolicy.decide` only receives per-region entity counts (no store/position access), so
  the *trigger* can be genuinely density-driven but the *split partition* (which entities move)
  is still constrained to whatever `LongPredicate movesToNew` can express without position lookup
  — likely still id-based, documented honestly as a scope gap rather than silently glossed over.
  A unit test (fabricated count maps in `RegionCoordinatorTest`) covers the decision logic cheaply;
  the live oracle's job is only to prove a *firing* policy (log the decisions so the proof isn't
  vacuous) stays hash-flat across region counts. ~1 session.
- **`MergeSystem` honest-scope gaps** (unchanged from session 54): no `ItemEntity.target`
  modeling; "other" scanned in entity-id order not vanilla's spatial-index order.
- **B2 — GameRules freeze:** deferred until `HealthSystem` needs `MOB_GRIEFING`. 1 session.
- **Deep §2 cleanse:** dissolve `Level`, real entity SoA columns from MC, `PalettedContainer` per
  region fully owned. Hard: 10–20 sessions.

## Next steps

1. **Fuller split/merge policy (increment b)** — ~1 session, see above.
2. **Deep §2 cleanse** — Level dissolution, real SoA columns. Hard: 10–20 sessions.
3. **Mod loader** — discovery, classloading, packaging. Meaningful only after Layer 2 exists.

## Remaining effort estimate

Split-merge policy (b): ~1 · deep cleanse: 10–20 · mod loader: 5–10.
**~16–31 sessions to "done."** (Multi-chunk oracle increment (a), previously bundled into a
1–2 session estimate, is closed; increment (b) is the now-isolated remainder.)
