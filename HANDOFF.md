# HANDOFF — session 50 (2026-06-12)

**State: COMMITTED and GREEN.** 160 tests, all 5 replayDiff gates PASS.
Branch `feat/block-writes-spatial-regions`. Item-4 step 1 (ownership-based snapshot capture) complete.

## What was done this session

**Item-4 step 1: ownership-based snapshot capture** — complete, committed.

Three-part change:
1. **`patches/server/0023`** — `ChunkMap.latticeVisibleChunkKeys()` (FULL+ chunk keys accessor)
   + `MinecraftServer.java` call site updated to pass `loadedChunkKeys` to `syncFromMC`.
2. **`patches/server/0024`** — Bug fix: filter to FULL+ chunks only (avoid deadlock from
   `Level.getChunk()` triggering async generation for sub-FULL chunks).
3. **`patches/server/0025`** — Compile fix: use unqualified `FullChunkStatus` (already in scope
   in `net.minecraft.server.level`).
4. **`src/main/java/io/github/mainulf/lattice/LatticeServer.java`** — `syncFromMC` overloaded:
   - `syncFromMC(Iterable<Entity>)` — backward-compatible single-arg form, delegates to 3-arg.
   - `syncFromMC(Iterable<Entity>, Level, Iterable<Long>)` — new form; when `SPATIAL_REGIONS`
     is set and `allLoadedChunkKeys` is non-null, routes each key via `regionForChunk` into the
     correct region's snapshot set before `capture()` runs.
5. **`build.gradle.kts`** — Added `ChunkMap.java` to `patchedMcSourceSet` includes so the
   patched `latticeVisibleChunkKeys()` method is compiled and shadows the MC jar at runtime.

**Gate results (all PASS 30/30):**
- `./gradlew replayDiff` — PASS
- `./gradlew replayDiff -Dlattice.spatialRegions=true` — PASS
- `./gradlew replayDiff -Dlattice.blockWriteCarved=true` — PASS
- `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` — PASS
- `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` — PASS

## Architecture note (for next sessions)

The `syncFromMC(entities, levelHint, allLoadedChunkKeys)` overload keeps `LatticeServer`
MC-type-free for the key-routing logic — the patch side iterates `chunkMap.latticeVisibleChunkKeys()`
and passes the result as `Iterable<Long>`. The only MC import added to LatticeServer is the already-
present `Level` (for `levelHint`). No `ServerLevel`, `ChunkMap`, or server-level types in src/.

The FULL+ filter in `latticeVisibleChunkKeys()` is critical: chunks in visibleChunkMap but below
FULL status are still being generated, and calling `Level.getChunk()` on them from the main thread
triggers async generation work that deadlocks the tick loop (watchdog triggers at 60 s).

## Patches now: 0001–0025

Patches 0023–0025 are the item-4 step 1 additions. 0001–0022 are unchanged.

## Critical invariants (unchanged — do not break)

- `BlockSource` stays MC-free in `ecs/`. No MC types in `ecs/` package.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
- `repartitionBySpatialChunk()` AFTER `applyToMC`, BEFORE next `syncFromMC`.
- All oracle fixtures stay in chunk 0 (x=0..15).
- NEVER edit `VanillaStateHasher.java` to make a gate pass.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction (clear+capture cycles in-place).

## Next steps

1. PoC data collection: `./gradlew runBenchmark` — capture `build/poc-singleregion.csv` and
   `build/poc-multiregion.csv`. PocBenchmark already runs DeterminismHarness + MSPT curves at
   cores 1/2/4/8 per HANDOFF-48 cached recon (80% ready, just needs a run with current tree).
2. Deep §2 cleanse: region-owned chunk storage, entity SoA, Level dissolution — the 10–20 session pole.
3. Mod loader wiring: 5–10 sessions.

## Remaining effort estimate

PoC curves: 1–2 sessions · deep cleanse: 10–20 · mod loader: 5–10. **~16–32 sessions to "done".**
