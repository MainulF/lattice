# HANDOFF — session 34 (2026-06-05)

**State:** 114/114 tests green. `replayDiff` PASS 30/30 1-core and 4-regions/4-schedCores (ice-vs-grass discriminating world).

**Completed this session:**
- Committed work/server ice-strip scenario + `ItemEntity` carve guard → patch `0007`
- `LatticeServer`: `blockSnapshot` → `blockSnapshots[N]`; `syncFromMC` partitions chunk keys by `regionFor(entityId)` — per-region snapshot ownership
- All gates re-verified post-refactor

**Key files changed:**
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java`
- `work/server/net/minecraft/server/MinecraftServer.java`
- `work/server/net/minecraft/world/entity/item/ItemEntity.java`
- `patches/server/0007-*.patch`

---

## Next step

**`view.blocks().blockState(x,y,z)` API.**

`BlockSource` currently exposes only `surfaceHeight` and `frictionBelow`. To support systems that need raw block type (redstone cascade, lighting, etc.), add a block-state ID method.

**Constraint:** `BlockSource` must stay MC-free (`ecs/` package). Expose an opaque `int` state ID (or `String` resource key), not `BlockState`.

**4b.0 method:** write the discriminating test first — a system that produces different output for two different block types, fails with `BlockSource.NONE`, passes with the real snapshot.

**After that:** Phase 7 PoC — 10k entities, MSPT-vs-core-count + flat-hash-vs-core-count. The flat hash is the thesis.

---

## Critical invariants (do not break)

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero, IEEE-754.
- `actualDy = ny - pos.y()` (not `vy`) in `LiveMovementSystem` movSq.
- All oracle items stay within chunk 0 (x=0..15). Chunk 1 not loaded in carved mode.
- `blockSnapshots[i]` wired to `schedulers[i]` once at construction; `syncFromMC` routes each entity's chunk to `blockSnapshots[regionFor(entityId)]`.
- `BlockSource` stays MC-free (`ecs/` package). Never put `BlockState` through `View`.
- `vanillaTick.run()` before `coordinator.tick()`, always on the calling thread.
