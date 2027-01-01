# DECISIONS — Lattice

Lightweight ADR log. Append a dated entry for every pinned choice.

---

## 2026-10-02 (session 65c) — item carves off by default: they are exact only on open ground

**Report.** On the dist server, "when I drop items they disappear". Reproduced on a copy of the
user's world against a true vanilla run: a dropped item under trees/a roof/in a cave was moved to
the column's top surface (emerald: vanilla rests at y=66, carved at y=75 on a treetop; cave mob
drops jumped to the surface) — from the player's view, gone.

**Cause.** `LiveMovementSystem` has no block collision: it clips y to the WORLD_SURFACE height of
the pre-move column and nothing else — no roofs, walls, slabs or caves. Every gated fixture is flat
open ground, so every gate passed. Reading further, `healthCarved`/`fireCarved` seed once and then
write the ECS value back each tick, overwriting damage vanilla applies (fire/lava/campfire etc.)
outside the modelled cases, and `RegionBlockSnapshot` sections are adopted once and never refreshed
from MC, so player block edits below the surface never reach the item systems.

**Decision.** All six item carves ship **off** in `dist/lattice.properties` (`LaunchTest` asserts
it). Items cost almost nothing per tick, so this gives up no measurable speed; parallel mob movement
stays on. New fixture `-Dlattice.terrainScenario` (live scenario: an item under a roof block, one
sliding into a 2-high wall) is a must-FAIL gate line: it fails until item physics does real
collision, and a carve may not ship on again before it passes. Also fixed: `-Dlattice.x=false` on
the command line left the property present, and flags are presence-checked, so it read as **on**;
`Launch.apply` now clears false/empty command-line flags (after letting them win over the file).

**Lesson.** Open-ground fixtures can't discriminate collision. A carve's gate needs a fixture
with the geometry the mechanic actually depends on before it ships on by default.

## 2026-10-02 (session 65, A2b) — mixed-mob fixture, hash-run reproducibility fixes

`-Dlattice.benchMixed` spawns 30 vanilla types (villagers, frogs, allays, slimes, horses, armour
stands, ...) with every 40th riding the previous one. Coverage: all except Allay, ArmorStand, Camel
and Squid (which override `travel`) take the parallel path; riders and vehicles stay serial
(`deferredByClass` in the sanity line). Gated at 1/4/8 cores and at 1/8/16 combined with
`benchVaried` and a shuffled schedule.

The fixture first diverged at **one core against itself**, so the cause was vanilla
non-reproducibility, not the parallel code. There were two causes:
- `ShufflingList` (brain `RunOne`/`GateBehavior`) used an unseeded `RandomSource.create()`. In hash
  runs (`lattice.tickLimit`) every list now gets the same fixed seed. It is not a creation ordinal,
  because lists are also decoded by codec during resource loading, where order is not fixed.
- Forced chunk tickets make two further rings FULL **asynchronously**, and villager pathfinding/POI
  search (48 blocks) read whichever have arrived. This caused about 1 divergence in 20 runs at
  tick 20. The bench now loads those rings synchronously before spawning. After the fix there were
  38 consecutive passes, 22 of them across 1/4/8/16 cores with shuffle.

`liveBench`'s stuck=0 assertion is waived only for `benchMixed`+`benchVaried`: vanilla itself leaves ~24 wide mobs in
walls next to the 1-block varied features. The hash still covers them.

`-PbenchVanilla` drops the carve flags, so liveBench can measure the unmodified tick path. Earlier
README "vanilla" numbers had carves on. Corrected numbers: flat 2.05×, varied 1.61×, mixed 1.25×
at 16 threads. Mixed is bounded by serial mob AI, which is the next Phase A target.

**Phase B constraint (recorded now):** mod entity and block classes must default to *ineligible*
(`ELIGIBLE`) and *non-inert* (`INERT`). The `getDeclaredMethods` walks already treat any override
as unsafe, but a content API must not let a mod opt in without stating its effects are self-only.

---

## 2026-10-02 (session 65, A2) — parallel block effects + push neighbours (probe pass)

**Mechanism.** The serial tail of A1 is split: **A** (serial, tick order) replays each mob's queued
shared effects; **B** (parallel) per mob runs `applyEffectsFromBlocks` *if* it provably touches
only that mob, and gathers its push neighbours (`getPushableEntities`); **C** (serial, tick order)
runs the rest of `aiStep`, skipping block effects done in B and using B's neighbour list re-filtered
(removed / no longer intersecting / no longer `pushableBy`). Velocity pushes stay serial (double
addition order matters).

**Self-only proof (`latticeBlockEffectsSelfOnly`, read-only, decided before executing).** Not on
fire or freezing (extinguish sound); every non-air block in the hull of this tick's movement boxes
(old position, recorded movements, position; inflated 1e-7 — the swept/axis-stepped traversal
stays inside it) and the block stepped on is `inert`: no class below `Block` declares
`entityInside`/`stepOn` and no class below `Fluid` declares `entityInside` (`getDeclaredMethods`
walk — `getMethod` misses protected; any failure = not inert). Mob classes declaring any of the
block-effect methods below `LivingEntity`, or `pushEntities`, keep the serial path. Skipped
entirely while debug block-intersection subscribers exist (they write to the level).

**Cross-entity reads in B.** Neighbour gathering evaluates `isPushable` on other mobs, which fills
their lazy `inBlockState` cache and `lastClimbablePos` — always the same value (positions are fixed
in B), whichever thread writes it. Accepted as benign; documented in `ParallelMobMove`.

**Fidelity.** Block effects and neighbour gathering now see the world before earlier mobs' C-pass
pushes/damage; all A effects precede all C tails. Deterministic; not vanilla order (s65 policy).

**Gates.** New `-Dlattice.benchVaried` fixture (per-cell drops incl. lethal, water, lava, cobweb,
powder snow, ladders, slime/magma/honey/soul sand): identical hashes 1/4/8 + shuffle, ~54 deaths,
19% of mob-ticks probed (fluids spread) so both paths run. Sanity `stuck` now uses `isInWall`
(the old no-collision test flagged mobs touching ladder plates — vanilla also scored 134).

**Measured** (300 ticks, no mods): flat fixture vanilla 22.1 ms → 8 cores **11.8 ms** (4 cores
13.4); varied fixture vanilla 27.5 → 8 cores 18.0. 1-core overhead (“deferral tax”) ≈ 2–3 ms.

## 2026-10-02 (session 65, A1) — parallel vanilla mob movement

**Mechanism.** In the entity loop an eligible mob runs `aiStep` up to `travel()` and is deferred
(`ParallelMobMove.defer`). After the loop all deferred travels run in parallel (batches of 16, a
fixed pool of `schedCores-1` daemon workers + the main thread), then each mob's tail runs
serially **in tick order**: queued shared effects (entity-section `onMove` + waypoints,
`checkFallDamage`, movement emission/sounds), then the rest of `aiStep` (block effects, freezing,
auto-spin, `pushEntities`, drowning).

**Why it is deterministic.** During the phase a mob writes only its own fields and reads blocks
(unchanged in the phase) and collidable entities, which are never deferred. Eligibility
(`ClassValue`): `travel` declared by `LivingEntity`, `move` and `canBeCollidedWith` by `Entity`,
not a `Player`; also not a passenger/vehicle/fall-flying, horizontal speed² ≤ 16 (so a mob in an
entity-ticking chunk cannot read past the FULL ring). Workers must not call
`ServerChunkCache.getChunk` (it hops to the blocked main thread → deadlock); under `onWorker()`
it reads `getVisibleChunkIfPresent(...).getChunkIfPresent(status)` and throws if a load was needed.

**Fidelity.** Not bit-identical to vanilla (a mob travels after every mob's AI, not right after its
own) — allowed by the s65 product decision. Identical at any core count.

**Gates.** `liveBench -PbenchNoMods -Dlattice.parallelMobs -Dlattice.hashMobs` (hash adds
onGround, yRot, health, fallDistance): identical hashes at 1/4/8 cores and with
`-Dlattice.parallelMobsShuffle=<seed>` (permuted batch claim order); negative control
`-Dlattice.parallelMobsUnorderedTail` (tails in completion order) diverges at tick 32. liveBench
now fails if any mob ends inside a solid block (`sanity stuck=0`). On by default in
dist/lattice.properties; replayDiff gates do not set it.

**Measured** (2000 AI mobs, 120 ticks, no mods): vanilla ≈ 22.2 ms; 1 core 25.8, 4 cores 18.0,
8 cores 16.7 ms. The serial tail (~8 ms/tick; block effects, pushEntities, flush) is now the floor.

## 2026-10-02 (session 65) — product direction: multi-core vanilla, suites, client split

**Goal (user, restated):** a mod loader that makes Minecraft fully multi-core, so many-core
(older) CPUs out-run single-threaded vanilla. Own mods only; no Fabric/Forge compatibility. Ships
with example mod suites (performance incl. a Sodium-style renderer, mobs, swords, ...).

**Decisions (user):**
- Parallel vanilla work (mob AI, block entities, redstone, random ticks) is **core, on by
  default** — a bare Lattice server must beat vanilla on the same many-core CPU.
- Fidelity for those ports: **identical at any core count, behaviourally faithful, NOT
  bit-identical to vanilla** (vanilla AI shares RNG and depends on iteration order). §1
  determinism (core-count/schedule invariance) is unchanged; the vanilla-parity oracle applies
  only to the existing item/block carves.
- Client: a Lattice client is required **only for content mods**; vanilla clients can join
  performance-only servers.
- Order: A parallel vanilla → B content API → C client loader → D suites. All four are in scope.

## 2026-10-02 (session 64, M4+M5) — dev kit, distributable server, live benchmark

**Dev kit.** `publishToMavenLocal` publishes the main jar as `lattice-api` with a hand-written pom
(kotlin-stdlib only): `from(components["java"])` would leak VanillaGradle's local MC dependency
into the pom. Mods touch only the MC-free packages, so they compile without MC.
`examples/regen-mod` is a standalone Gradle project against it.

**Distributable server.** `./gradlew dist` copies runServer's jar classpath into `lib/`, the
patchedMc classes as `patches/lattice-patches.jar` (first on the classpath), and `dist/` (start.sh,
lattice.properties). `io.github.mainulf.lattice.Launch` loads lattice.properties into `lattice.*`
system properties before `net.minecraft.server.Main` (flags are presence-checked, so `false`
means unset; `0` cores = available processors). The classpath is read via `provider {}` — a
`tasks.named("runServer").map {}` provider carries a task dependency and started a real server.
Defaults: one region, all cores on entity-range fan-out (the benchmark's scaling axis).

**Live benchmark.** `-Dlattice.benchScenario` (implies the live path) force-loads a 6×6 chunk area
plus a one-chunk border (edge chunks never reach entity-ticking) and spawns `benchMobs` AI mobs.
`latticeSettleEntities` now pumps via `server.managedBlock`: entity-section loads are server tasks
stamped with the current tick, which `MinecraftServer.shouldRun` defers mid-tick otherwise (the
spawn chunk only worked because it was loaded before tick 1). `liveBench` asserts identical hash
sequences across core counts; a 300-mob 1-vs-4 run is in gates.sh. Result (README): parallel step
23.6 → 6.8 ms from 1 to 8 cores, MSPT 46.5 → 31.2; the rest is serial vanilla mob AI.

## 2026-10-02 (session 64, M3) — lifecycle hooks and commands for mods

`ModContext` gains `registerCommand(name, permission, handler)`, `onServerStarted`,
`onServerStopping` and `onTickEnd`. All four run on the main server thread, outside the regional
step, and see the server only through the MC-free `ServerInfo` (tick, regions, cores, ECS entity
count, last step time, mod ids) — so mods still never touch MC objects and `mod/` stays MC-free.
Hooks fire in mod init (dependency) order; a throwing hook is rethrown naming the mod.

Commands are Brigadier literals with one optional greedy-string `args` argument, registered on
the server's dispatcher after `initServer` and again on `/reload` (the dispatcher is rebuilt).
Permission 0–4 maps to MC's permission levels. A name used by two mods, or colliding with an
existing command, is a startup error — no silent shadowing. Registration after init throws.
Built-in `/lattice` prints the engine status line. Verified live: the herd mod's `/herd` is
dispatched by the live scenario fixture (`-Dlattice.dispatchCommand`) and its hooks log.

## 2026-10-02 (session 64, M2) — parallel entity API over every real entity

**Mirror, not carve.** When any mod registers a system, every entity the overworld's entity loop
ticked (mobs, players, and items when no item carve is on) is mirrored into the stores after the
loop: `EntityKind` (registry id + ITEM/LIVING/PLAYER/MOB/MONSTER flags) once, then `Position`,
`Velocity` and `Health` fresh each tick. Mod systems run in the regional step on that frozen
snapshot, across regions/cores like engine systems. Vanilla still runs AI/physics; the mod layer
is additive. Mod-attached components persist while the entity lives; an entity that stops ticking
is killed from the stores (and `reconcileEntityLifecycle` skips mirrored ids).

**Write-back by identity.** The mirror keeps the record instances it stored; after the step any
component that is not the same instance was written by a system and is applied to MC
(`setPos`, `setDeltaMovement` + `hurtMarked`, `setHealth`). Players are never written. Item
entities owned by the carve keep their own sync/apply path; items mirrored while
`movementCarved` is off are read-only (`MOVEMENT_CARVED` guards their write-back).

**Entity RNG in hash runs.** Vanilla seeds each entity's `random` from a shared source, so spawn
interleaving would leak into mob AI hashes; in hash runs `Entity` seeds from a creation ordinal
(`LATTICE_RNG_ORDINAL`), identical in both runs. Live servers keep vanilla seeding.

**Fixture: settle entity sections.** Entity-section loading is async and budgeted by
`haveTime`, so the live scenario's mobs appeared at a timing-dependent tick (intermittent gate
FAILs). `ServerLevel.latticeSettleEntities` pumps ticket updates/tasks/entity manager until the
chunk is entity-ticking before spawning; init throws if it doesn't settle in 10 s.

**Gates.** `herd` test mod (hop: 1/8 chance per LIVING non-player per tick to jump via
`view.rng()`; wear: armor stand −0.05 HP/tick). It changes behaviour, so it is loaded in both runs
(`-Dlattice.sharedModsDir`) and the oracle compares 1 core against 4 regions/4 cores (plain and
spatial). Negative control (`!` line in gates.sh): herd loaded carved-only must FAIL. Health
write-back verified: armor stand ends at 18.50 = 20 − 30×0.05.

## 2026-10-02 (session 64, M1) — live integration on the normal tick path

**Hook placement.** Without `lattice.tickLimit` (or with `-Dlattice.liveScenario`), MinecraftServer
runs `lattice.tickLive(tickChildren)`; the overworld's `ServerLevel.tick` calls
`LatticeServer.liveBeforeEntities` (sync of owned items, filtered by vanilla's own ticking
predicate: not removed, not frozen, in entity-ticking range) before `entityTickList.forEach`, and
`liveAfterEntities` (regional step = gamerule freeze + `coordinator.tick`, then `applyToMC`,
then spatial repartition) after it, before block entities. This refines the GlobalTickThread
invariant: the regional step now runs *inside* the vanilla tick's call stack, but still on the
calling thread and with no vanilla work concurrent with it — the property the invariant exists for.

**Ownership.** `LatticeServer.owns(e)` = overworld, non-passenger `ItemEntity`. Every carve guard
is `FLAG && owns(this)`, so other entity types, other dimensions and riding items keep vanilla code.
The syncFromMC non-item filter only matters on the oracle path (the live list is pre-filtered;
negative control removing it still passes live — expected).

**Bug found: Entity/ServerExplosion/ServerChunkCache were never compiled.** The `patchedMc`
source set uses an explicit include list; `Entity.java` and `ServerExplosion.java` were patched
(§2.6–2.9 fire/lava/void/explosion guards) but not listed, so those guards were dead code and
vanilla ran in their place. All three are now listed; full matrix re-run green.

**Snapshot capture must not advance world loading.** `RegionBlockSnapshot.capture` used
`level.getChunk`, which for a FULL-ticketed chunk with a pending future pumps the main-thread
queue (ticket updates, entity-section loads). Under `spatialRegions` this made entities appear a
tick earlier than vanilla (carved hash N == vanilla hash N+1). Now `getChunkNow` + skip-if-not-ready
(no owned entity can be in a non-ready chunk). The live scenario also flushes ticket updates at
init (`ServerChunkCache.latticeFlushTickets`) and asserts its chunk is FULL.

**Known live-only deviations (documented, not gated).** (1) Vanilla's resting-item shortcut
(`(tickCount+id)%4` movement skip) is disabled in hash runs but active on a real server; the ECS
always moves items — physics is unchanged, only the skip optimisation differs. (2) Explosions
outside the entity loop stage BombDamage before sync; `seedHealthOnce` handles it. (3) Lattice
ticks only while the overworld entity section runs (`emptyTime < 300`), same as vanilla entities.

**Gates.** `-Dlattice.liveScenario=true` at 1 core, `regions=4/schedCores=4`, and
`mergeCarved+spatialRegions+regions=4/schedCores=4`. Before implementation the first FAILed at tick 5.

---

## 2026-10-01 (session 63c) — §1.6 chunk ownership; falls order; merge target; baseline cache

**Chunk ownership (`ecs/ChunkOwnership`).** One total function over all chunks: the old hash
stripe plus an ordered log of `Merge(from,to)` / `Split(from,to,pivot)` ops. With an empty log it
is exactly the old `regionForChunk` (unit-tested), so no existing gate can move. Under
`-Dlattice.spatialRegions` + `-Dlattice.dynamicSplitMerge`, split/merge are ownership ops: the
split pivot is the median occupied chunk in (x,z) order (a region in one chunk does not split),
entities move with their chunk, and `rehomeChunkState` moves every chunk-keyed queue (falls,
fluids, block ticks, block events, dedup keys) and snapshot section to the new owner. New entities
are routed by chunk owner from their first sync. Without `spatialRegions` regions stay identity
shards (`id % n`) and the odd-id split is unchanged — consistent, because nothing chunk-keyed is
drained per region there (all chunk queues drain globally in vanilla order).
- *Why a check, not a hash:* on HEAD the old split moved odd ids, and the next tick's spatial
  repartition silently moved them back — results stayed identical (queues drain globally), so no
  hash can see it. `-Dlattice.checkOwnership` asserts the invariant directly: an entity that did
  not change chunk since the last repartition is already in its chunk's owner. The check applied
  alone to the pre-63c split code throws ("entity 1 in region 1 but its unchanged chunk (0,0) is
  owned by region 0"); the fix passes. It also asserts every queued chunk entry (falls, fluid and
  block ticks, keys, block events) sits in its chunk owner's bucket, right after each topology op
  and at every repartition.
- *Gates:* `multiChunk + spatialRegions + dynamicSplitMerge + regions=2 + checkOwnership`, plus
  that with `fluidScenario + fluidStrict` (60 ticks) and with `fallingCrossChunkScenario +
  fallingBlockCarved`. Only the last actually rehomes queued state (the split logs `rehomed=1`:
  the chunk-(0,1) sand's pending fall); in the fluid gate the chunk-(0,1) ticks are first staged
  after the split (`rehomed=0`). Negative control: skipping `rehomeChunkState()` in the split
  throws ("resolvedFalls entry ... in region 0 but its chunk is owned by region 1").
- *Merge path is unit-covered only:* at regions=2 both scenario chunks hash to region 0, so the
  live `merge(1,0)` and its rehome move nothing (`rehomed=0`); `ChunkOwnershipTest` covers merge.
- The multi-chunk item moved from z=origin+24 to
  +26: at +24 its AABB grazed the channel's end cap, a horizontal collision the carved movement
  model does not do (that combination failed on HEAD with or without split/merge).

**Falls apply order.** Vanilla drains due scheduled ticks in one global (triggerTick, priority,
subTickOrder) order; Lattice applied resolved falls in region-index order, so two falls due on one
tick in different regions took entity ids in the wrong order. `PendingFall.seq` (a global schedule
counter) is carried into `ResolvedFall`; the host k-way merges the regions' lists by seq (each list
keeps its own order — the same-tick fixpoint may reorder within a region, and a falling cascade is
single-column, hence single-region). Oracle `fallingCrossChunkScenario` (second chunk's sand placed
first): FAIL at regions=4 before, PASS after; regions=1 passes either way.

**Merge target.** `ItemEntity.target` is mirrored into a `MergeTarget` component on every sync
(via `ItemTargetAccess`, implemented by the patched ItemEntity); MergeSystem skips pairs with
unequal targets, as vanilla does. Mirrored, not seeded once: `GiveCommand`/`AdvancementRewards`
call `setTarget` after `player.drop` has added the entity. Oracle `mergeTargetScenario`: FAIL
before, PASS at regions=1 and 4.

**Out of scope — merge scan order.** MergeSystem scans candidates in entity-id order; vanilla
walks `EntitySectionStorage` order. That only matters with three or more mutually mergeable items
in one tick, and it is policy fidelity (MergeSystem is the item policy; the engine mechanism is
the `MergeResolver` hook), not determinism: Lattice's order is total and schedule-invariant.
Porting vanilla's section-walk order belongs with the policy port, not the engine.

**Baseline cache.** replayDiff caches the vanilla hashes under a SHA-256 of the compiled classes
(main, kotlin, patchedMc, resources), the build script, the tick count and the vanilla flags;
`-PreplayDiffFresh` bypasses it. Cached == fresh validated once; a regions=2 gate went from 32s to 16s.

**Tests:** 236 (+5 ChunkOwnershipTest, +1 MergeTargetTest). Full matrix 32 gates.

---

## 2026-10-01 (session 63b) — §2.8 event bus + §2.5(b) partition hook

**Decision:** both event kinds go through `ModContext`, and both are frozen at the end of init.
- **Decision events** (`DecisionEvent<C,T>`, id `ns:name`): `EventBus.decide` folds the handlers in (priority, mod id, subscription order), never in init or jar order. Subscribing after init, or deciding before the freeze, throws.
- **Observation events** are inbox payloads of a `Comparable` type. The handler is a system registered with `PhaseScheduler.registerOnce`, so it runs once per region per tick, not once per entity chunk under parallelism, and it receives payloads sorted naturally (independent of the sending region). It needs a non-opaque `Access`, like any system.
- **Partition hook:** `setBlockUpdatePartitioner`, at most one mod; a second mod throws naming both. Every partition is checked (an identity multiset plus a per-part position sort), and a dropped, duplicated or invented update throws. Independence of the parts can't be checked; that is the mod's contract.

**Tests:** 5 in `EventBusTest`:
- the decision fold equals 18, not the init-order 19, for every discovery order;
- observation across 2 regions at parallelism 4, where the order is visible and each event is handled exactly once;
- partition validation.

Negative control: removing the sort in `EventBus.freeze` fails the decision test.

**Out of scope (argued 63c):**
- *Engine-published decision events:* a decision event is a hook at a carved decision point; the bus has no engine publisher yet because no carved mechanic has a decision mods may override. The first one adds its event with the carve, gated by that carve's oracle.
- *Live mod-partitioner gate:* nothing on the live server calls `Commit.enqueueBlockUpdate` (carved block ticks, events, fluids and falls run through their own queues, not the BLOCK_FX cascade), so the cascade never runs live and a live gate would never call the partitioner. The partition check is unit-covered (`EventBusTest`, `BlockCascadeTest`); the live gate comes with the first policy that emits cascade updates.

---

## 2026-10-01 (session 63a) — §3 mod loader

**Decision:** `-Dlattice.modsDir` loads every jar carrying `lattice.mod.properties`
(`id`, `version`, `entrypoint`, `depends`). Discovery order never reaches world state:
- init order is a topological sort with ties broken by mod id;
- system ids are `modId:name`, and the RNG key and same-priority tie-break both use the id (verified before building).

**Mechanics:**
- All mod jars share one `URLClassLoader`, so one mod's component class is the same `Class` in every mod.
- `registerSystem` takes a factory, giving one instance per region.
- Startup errors: a duplicate mod or system id, a missing dependency, a cycle, an intra-phase conflict (mod/mod or mod/engine, checked through the new `PhaseScheduler.validate()`), registration after init, and an `ACCESS` that isn't public static (a Kotlin companion missing `@JvmField`). That last case used to run silently opaque.
- Mods register after engine systems, and the flag is unset by default, so existing gates are untouched.
- Split regions reuse the pre-built `regions[]`, so mod systems survive split and merge.

**Tests:** 9 in `ModLoaderTest`. Real `wind` (Kotlin) and `drift` (Java, uses wind's component) jars come from the `testmod` source set, deliberately kept off the test classpath. Per-tick hashes are identical across jar order × 1/4 cores. Negative control: flipping the id tie-break fails the ordering test.

**Gates:** two new replayDiff gates: the read-only `probe` mod at regions=4 (ran 292×) and an empty mods dir. Full matrix: 26/26 PASS, 225 tests.

**Also:** game-rule keys are `GameRule.id()`, i.e. bare snake_case (`random_tick_speed`); the B2 test and javadoc are fixed.

---

## 2026-10-01 (session 62d) — B2: game rules frozen per tick

**Decision:** systems read game rules only through `View.gameRules()`, an immutable MC-free
`GameRuleSnapshot` (rule id → int, booleans 0/1). `LatticeServer.tick(vanillaTick, liveRules)`
copies MC's `GameRules` after the global step and before `coordinator.tick()`; the coordinator
pushes the same snapshot into every region's scheduler at tick start (so split-off/added regions
get it too). A rule changed mid-tick (commands, command blocks) is seen by systems from that tick's
regional step on — never mid-phase, identically across regions. Unknown rule ids throw (a mod typo
fails loudly). Not gated by B2 being "needed": the mechanism is cheap and §2.7's contract is that
systems never read live mutable host state. 3 unit tests (`GameRuleSnapshotTest`); 58 rules in the
live snapshot.

---

## 2026-10-01 (session 62c) — §2.4 lighting: oracle gate, no carve

**Decision:** vanilla 26.1 light data already lives on chunk sections (Starlight-style level
propagation, §2.4's target). Propagation is mod policy (CLAUDE.md), so the engine deliverable is the
proof that Lattice's region scheduling cannot change light: `-Dlattice.hashLight` folds block+sky
light of the scenario chunks into the hash, after waiting (`waitForPendingTasks` +
`managedBlock`) for that chunk's queued light work — the settled field is an order-independent
fixpoint. Added to both blockTickScenario gates (lamp + fire change light over the run).
`-Dlattice.hashLight` alone is stable vanilla-vs-vanilla; the drop control still FAILs.

**Gap (determinism, not parity):** mid-tick light *reads* (mob spawning, crop growth) see whatever
the async light executor has finished — wall-clock dependent in vanilla too. Fix when a carved
mechanic reads light: an end-of-tick light settle barrier (mechanism), so reads are a function of
tick number only.

Also: replayDiff now shares every `lattice.hash*` key with the vanilla run (hashLight first ran
on the carved side only).

---

## 2026-10-01 (session 62b) — §2.5 closed: engine owns every scheduled-tick and block-event queue

**Decision:** under `-Dlattice.blockTicksCarved` all block scheduled ticks (`ServerLevel.blockTicks`
schedule/hasScheduledTick/willTickThisTick) go to region queues (`PendingTick`, `(pos,type)` dedup)
and drain at vanilla's drain point in `(triggerTick, priority, subTickOrder)` order, each run
through vanilla's own `tickBlock`. `willTickThisTick` = drained-but-not-yet-run set. Under
`-Dlattice.blockEventsCarved`, `ServerLevel.blockEvent` (pistons, note blocks, chests, …) goes to
per-region FIFOs with a global insertion seq; `runBlockEvents` polls the smallest head (vanilla's
`removeFirst`), same loop-until-empty and reschedule semantics, same dedup. The fluid intercept now
covers all fluids (lava runs via fallback in the same drain slot).

**Scope argument — fire/redstone/pistons are closed, not open:** §2.5 asks for region-owned queues
drained in a phase with position-deterministic order. That mechanism is now engine-owned for every
queue vanilla has. What a tick *does* (redstone propagation, fire spread, piston movement) is
behaviour = policy = mod (CLAUDE.md mechanism/policy split); the engine runs vanilla's own handlers
for them. The "redstone wall" partition hook is a mod-facing API (§2.5(b), Phase 6) and lands with
the mod loader.

**Oracle:** `-Dlattice.blockTickScenario` (observer clock across the chunk 0/1 seam driving a piston
on each side — regions 0 and 2 at regions=4 — plus a lamp, fire on netherrack by planks, lava + water
sources). Gates: block ticks + events + fluids at regions=1 and regions=4/schedCores=4, 100 ticks.
Negative controls must FAIL: `-Dlattice.blockTicksDrop`, `-Dlattice.blockEventsDrop`.

**Harness fixes found by the controls:**
- Async worldgen made the FULL chunk set timing-dependent → block hash pinned to chunks (0,0)/(0,1).
- `Level.random`/`randValue` were unseeded → seeded in harness mode (`lattice.tickLimit`).
- `runBlockEvents`' `shouldTickBlocksAt` is false with no player, so every event was rescheduled
  forever in *both* runs (the drop control PASSed). Harness mode now uses the same "tick everything
  loaded" gate as `latticeShouldTickPosition`.

**Known gaps:** saved-chunk ticks (`addContainer`) bypass the intercept and the Lattice queues are
not saved with chunks; block-tick world writes are not mirrored into region snapshots (fluid
validation reads the live level, so it stays exact); overworld only; a rescheduled event staged
across a region repartition could be deduped against a different region's set.

**Workflow:** flag forwarding is now generic (every `-Dlattice.*` reaches the carved run; only
`*Scenario`/`hashBlocks`/`hashVerbose` reach vanilla), ending the forgotten-flag bug class.

---

## 2026-10-01 (session 62) — §2.5 water carve: optimistic compute, validated commit, per-component fallback

**Decision:** water scheduled ticks are Lattice-owned. `ServerLevel.fluidTicks.schedule` /
`hasScheduledTick` route WATER/FLOWING_WATER (overworld only) to region queues keyed by
`regionForChunk`, deduped on `(pos, type)` like `LevelChunkTicks`. At vanilla's own drain point
(right after `fluidTicks.tick`) `LatticeServer.resolveFluidTicks` drains every due entry across
regions, sorted `(triggerTick, priority, subTickOrder)` — equal to vanilla's per-container
DRAIN_ORDER + cross-container INTRA_TICK_DRAIN_ORDER for water — capped at 65536.

**Compute:** `ecs/FluidTickResolver` (MC-free) partitions due ticks into connected components
(Chebyshev xz ≤ 6, |dy| ≤ 3 — a superset of one tick's read/write reach), simulates each in drain
order with a private overlay, and emits `FluidOp`s in the exact order vanilla's
`FlowingFluid.tick` makes its calls. Components are independent, so region partition/order cannot
change results (unit-tested: partition + reverse-order invariance).

**Commit:** each modelled tick carries its entry-start read set. The host checks it against the
live level; match → apply ops through the real vanilla `setBlock` / `scheduleTick` /
`FlowingFluid.spreadTo` (so neighbour updates and re-entrant schedules happen in vanilla order);
mismatch or unmodelled → vanilla `tickFluid` for that tick and the rest of its component, and the
affected positions are re-read into the snapshots (self-heal).

**Why optimistic+validated, not "model everything":** neighbour updates from SET/SPREAD reach
arbitrary blocks. Restricting the model to air/water/inert full blocks (`LatticeFluidProps`:
collision `== Shapes.block()`, no dynamic shape, no shape/update hook override) keeps it exact
where it claims to be; validation makes any residual mismatch cost speed, never correctness.

**Known gaps:** lava drains in vanilla (interleaving + shared budget differ when both present);
saved-chunk ticks bypass the intercept; overworld only; fixture is a single straight channel.
Also fixed: `applyFallingBlockFalls` wrote into snapshots that had not captured the chunk,
creating all-air sections that a later `capture` (putIfAbsent) would keep —
`RegionBlockSnapshot.hasChunk` now guards both that and the fluid mirror.

---

## 2026-07-21 (session 61) — §2.5 neighbor-update cascade: closed, single-region. Supersedes session 60's "defer" decision

**Context:** session 60 left `-Dlattice.fallingStackScenario` as a deliberately-failing
discriminating probe and framed the fix as multi-session work, forking between (1) owning
propagation or (2) pivoting to sub-track E. Advisor's read this session: the 4b.0 prerequisite (a
test that fails for the right reason) was already satisfied by that probe — no new probe needed,
build the mechanism against it directly. Advisor also flagged that a *cross-region* cascade probe
would be a second consecutive non-discriminating failing test (cross-region is strictly harder than
single-region, which already failed for a known, overlapping reason) and steered away from it.

**What was built, in two steps because the first attempt exposed a second bug:**

1. **Same-tick fixpoint in `FallingBlockFxSystem.run()`.** After the once-per-tick delay countdown,
   entries due this tick are re-scanned against a local "vacated this tick" overlay (positions
   resolved earlier in the same pass, layered over the frozen snapshot) and re-tried until a full
   pass resolves nothing new — reproducing vanilla's live mid-tick re-read drain without touching
   the shared `BlockSource` (other systems in the phase still see only the frozen pre-tick
   snapshot; §1's compute/commit split is untouched). New unit test
   (`FallingBlockFxSystemTest.cascadesWithinTheSameTick_...`) drives this directly with a fake
   `BlockSource`, written and confirmed failing before the fix, per 4b.0.
2. **A second, genuine bug the first fix's own gate run surfaced:** with the fixpoint alone,
   `replayDiff -Dlattice.fallingStackScenario` moved from failing at tick 2 to failing at tick 4 — a
   **phantom third `FallingBlockEntity`** (`id=16` in `hashVerbose` output) that vanilla never
   spawns. Root cause: `applyFallingBlockFalls` (host, GlobalTickThread, after
   `coordinator.tick()`) calls the real `FallingBlockEntity.fall` for the bottom block first; that
   call's own `level.setBlock(pos, air, 3)` fires vanilla's still-live neighbor-update propagation,
   which re-enters the `FallingBlock` patch's `updateShape` hook for the block above — whose real
   Level state is still solid SAND at that instant, because *its own* resolved-fall conversion
   hasn't run yet (it's later in the same `applyFallingBlockFalls` loop). That re-entry called
   `stageFallingBlockSchedule` again for a position already resolved this tick via the ECS
   fixpoint, and the existing (session 60) `pendingFalls` dedup guard couldn't catch it — the
   original entry was already removed from `pendingFalls` when it fired. Fixed by adding a second
   dedup check in `stageFallingBlockSchedule` against `resolvedFalls[ri]` (not yet cleared until
   the end of that region's `applyFallingBlockFalls` pass), which correctly no-ops the phantom
   re-stage.

**Verification:** `-Dlattice.fallingStackScenario=true -Dlattice.fallingBlockCarved=true` now PASSES
30/30 (was failing tick 2 onward). The full pre-existing 17-gate matrix (sessions 55-60) re-ran
clean with no regressions, including the region-0-only lifecycle swap-test and both falling-block
gates from session 59 (the regression check for this session's `FallingBlockFxSystem.run()`
restructure). `./gradlew test`: 197 unit tests green (196 + the new cascade discriminator).

**Correctness claim, stated honestly:** the `resolvedFalls` dedup guard's correctness rests on the
30/30 gate matching vanilla bit-for-bit, not on a first-principles re-derivation of vanilla's exact
neighbor-update reschedule semantics (those are genuinely subtle — see session 60's trace). The
integration gate is the authority here; that's the honest claim, not a stronger one.

**Cross-region reasoning, confirmed at the design level (no probe needed, and none should be
built):** a falling-block cascade is always vertical — the block-below and block-above at any
point in a stack share the same `(x, z)`, hence the same chunk, hence the same region via the
chunk-ownership invariant (`regionForChunk`: "a chunk is never split across regions"). Both
entries in any vertical stack always route to and resolve within **one** region's
`FallingBlockFxSystem`. The only cross-region-shaped aspect of this mechanic is where the spawned
*entity* subsequently ticks (`entityId % numRegions` for movement) — that's ordinary entity
migration, unrelated to the block-schedule cascade itself. **This makes a cross-region
falling-block cascade structurally unreachable, not merely untested** — building a probe for it
would be a futile fixture with no code path to discriminate. Gate 17
(`fallingStackScenario -Dlattice.regions=4 -Dlattice.schedCores=4`) is relabeled accordingly: it
proves the intra-region cascade holds under N-core scheduling concurrency, not cross-region
behavior — see "Gate results, session 61" in HANDOFF. The real cross-region frontier for the rest
of §2.5 is *horizontal*-propagation mechanics (redstone, fluids, fire), where neighbor updates
cross chunk boundaries by construction; that is genuinely open and untested.

**New invariant (do not collapse):** `stageFallingBlockSchedule` now has two dedup guards —
`pendingFalls[ri]` (session 60, catches a second schedule while the original is still pending) and
`resolvedFalls[ri]` (session 61, catches a re-entrant schedule for a position already resolved this
tick but not yet cleared). They cover different, non-overlapping windows. A future cleanup that
"simplifies" these into one guard will silently reintroduce the phantom-entity bug this session
fixed — see HANDOFF "Critical invariants."

**Decision:** promote `-Dlattice.fallingStackScenario` from "known-failing probe" to a must-pass
gate (both the regions=1 and regions=4/schedCores=4 variants). §2.5 sub-track D's neighbor-update
cascade is now closed for the case that can occur (intra-region, vertical). The remaining D scope
is real vanilla mutators beyond falling blocks (fluids, fire, redstone, pistons) — horizontal
propagation, genuinely untouched, and the actual place a future cross-region probe would be
meaningful.

## 2026-07-21 (session 60) — §2.5 cascade probe: confirmed the neighbor-update propagation gap is real, not hypothetical

**Context:** continuing sub-track D past the falling-block slice (session 59). HANDOFF flagged the
neighbor-update cascade (stacked blocks retriggering via `updateShape`) as "the actual redstone
wall... genuinely open, multi-session work" and warned against defaulting into it without a
deliberately scoped probe. Advisor was consulted before writing any code.

**Advisor's read:** don't call the cascade "well-scoped" just because it stays inside the
`FallingBlock` class — scope is about how open-ended the *behavior* is, not which class it touches.
Advisor also predicted, from tracing `FallingBlockEntity.fall`'s `level.setBlock(pos, air, 3)`
(flag 3 = `UPDATE_NEIGHBORS | UPDATE_CLIENTS`), that a two-block vertical stack would likely turn
green *for free* — because vanilla's still-live `Block.updateNeighbourShapes` → `updateShape` path
would fire the top block's reschedule synchronously, meaning "Lattice owns the cascade" would be a
false reading of a passing gate (the same fixture-masked trap as the position-dedup bug last
session). Advisor's instruction: verify empirically before building anything, and don't call a
green result "done" without checking who actually did the work.

**What was built:** a probe fixture only — two SAND blocks stacked vertically (`groundY+1`,
`groundY+2`) over open air, at a fresh z-lane (`sz+5`), gated behind
`-Dlattice.fallingStackScenario` (added to both `build.gradle.kts` allowlists per the two-allowlist
gotcha). No new mechanism code — this reuses the existing `FallingBlockFxSystem` /
`stageFallingBlockSchedule` / `applyFallingBlockFalls` machinery from session 59 as-is.

**Result: the prediction was wrong in a more informative way.** The probe does not pass for free —
it **fails outright**, diverging from tick 2 and never reconverging through tick 15
(`replayDiff -Dlattice.fallingBlockCarved=true -Dlattice.fallingStackScenario=true`, 15 ticks, 14/15
mismatched). Root cause, traced via `hashVerbose`:

- **Vanilla's real behavior:** both blocks are scheduled at world-init with the same delay. Vanilla
  drains `LevelTicks` for a given tick by re-reading *live* block state as each `ScheduledTick` in
  that tick's batch is processed. When the bottom block's tick fires first (position-ordered
  drain), it calls `FallingBlock.tick()` → `isFree(level.getBlockState(pos.below()))`, converts to
  an entity, and removes the block. The top block's *own* independently-scheduled tick for that
  *same* game tick then fires later in the same drain pass, re-reads live state, sees air where the
  bottom block used to be, and falls **in the same tick** as the one below it.
- **Lattice's current behavior:** `FallingBlockFxSystem` evaluates every pending entry against the
  single frozen pre-tick block snapshot (the compute/commit split, §1, working as designed). The
  top block's own independently-staged entry (from its own `onPlace` at world-init) is checked
  against that frozen snapshot, sees the bottom block still solid (block writes are only applied in
  `applyFallingBlockFalls`, which runs *after* the whole `coordinator.tick()`), finds itself
  ineligible, and is **dropped** (per the drop-not-retry semantics ported from vanilla in session
  59). The top block only gets rescheduled when `applyFallingBlockFalls`'s real `level.setBlock`
  call fires vanilla's still-live neighbor-update path into `stageFallingBlockSchedule` — but that
  happens *after* this tick's `FallingBlockFxSystem` pass already ran, so the top block's fall is
  staged with a **fresh full delay**, landing roughly one delay-period later than vanilla.

**This is the real §2.5 boundary, now empirically confirmed rather than theorized:** the
scheduled-tick *queue* is single-owner (session 59's slice is real and correct for the case it
covers — a lone falling block with no upstream cascade). But *neighbor-update propagation* is not
Lattice's yet — it still runs through vanilla's live, mid-tick, re-read semantics, which is
fundamentally incompatible with the frozen-snapshot compute/commit split as currently structured.
Making this deterministic under the split (and under region parallelism, where the falling block
and the block above it could be owned by different regions/threads) is genuinely multi-session
work: it requires either (a) a same-tick fixpoint iteration in `BLOCK_FX` that re-evaluates newly
air'd positions until no more resolve, matching vanilla's live-drain effect while staying
deterministic under any thread count, or (b) reordering when block writes commit relative to the
phase, or some other redesign — not something to improvise mid-session.

**Decision:** do not attempt the fix this session. Per advisor's checkpoint: leave
`-Dlattice.fallingStackScenario` in place as a **known-failing discriminating probe** (not wired
into any "must pass" gate) for whoever picks up the propagation-ownership work next. Documented
honestly in HANDOFF rather than silently left for a future session to rediscover. This is a
deliberate fork point, not an oversight — see HANDOFF "Next steps" for the two live options (attempt
propagation ownership as its own scoped multi-session track, or pivot to sub-track E / mod loader
given D's easy slices are now exhausted).

**Files changed:** `work/server/net/minecraft/server/MinecraftServer.java` (probe fixture, commit
`c25e005d`), `patches/server/0034-*.patch` (regenerated), `build.gradle.kts` (two allowlist
additions for `lattice.fallingStackScenario`). No `src/main` changes — no new mechanism was
justified without first confirming the probe could fail for the right reason.

---

## 2026-07-19 (session 59) — §2 sub-track D first slice: Lattice-owned falling-block scheduled tick

**Context:** continuing sub-track C's "keep cleansing" direction. HANDOFF's own session-58 note
flagged D as "the larger, more open-ended [track]... don't default into it without deliberately
scoping a first slice." Advisor was consulted three times this session before/during
implementation — each call caught a real design flaw before code was built on top of it:

1. **First plan rejected:** relocating a real vanilla scheduled-tick mechanic's *side effect*
   (TNT explosion, or falling block resolved after `coordinator.tick()`) into a phase, while
   vanilla's `LevelTicks` still decides *when*/*whether* it fires, is "a no-op relocation with a
   regression test, not a §2 cleanse." Also rejected: a "prove cross-region ordering" oracle for
   two independent falling blocks — no genuine physical result depends on their relative order;
   forcing a hazard required inventing a shared-list race, which tests plumbing, not §2.5, and is
   non-deterministic (can false-green). Real scope: **Lattice must own the scheduling decision
   outright** — vanilla's own `LevelTicks` registration must never fire for a carved position.
2. **Second flaw, caught empirically before it could invalidate the whole oracle:** the
   replayDiff harness loads its scenario chunk via a `PLAYER_LOADING` ticket with **no
   `FLAG_SIMULATION`** (deliberate, so oracle entities don't double-tick through vanilla's real
   `entityTickList` — the harness already works around this with an explicit manual
   `tickNonPassenger` loop). Traced `ChunkMap.forEachBlockTickingChunk` →
   `DistanceManager.forEachEntityTickingChunk`, and `ServerLevel`'s `blockTicks` field:
   `new LevelTicks<>(this::isPositionTickingWithEntitiesLoaded)` — scheduled block ticks
   (`LevelTicks`) are gated on the **same** entity-ticking set, which is empty here. **Vanilla's
   own `FallingBlock.tick()` structurally never fires in this harness, for any position, at any
   tick count** — confirmed by an 8-tick vanilla-only run where a placed sand block never fell.
   This isn't specific to falling blocks — it blocks *any* scheduled-tick mechanic from ever being
   replayDiff-validated until fixed, making it a harness prerequisite for all of §2.5, not a
   fixture detail.

**The fix, in two independent parts (see "Files changed" below):**

- **Harness prerequisite:** `ServerLevel.latticeShouldTickPosition(long)` — returns `true`
  unconditionally under `-Dlattice.tickLimit` (bypassing the entity-ticking gate), falling back to
  the real `isPositionTickingWithEntitiesLoaded` otherwise (zero behavior change for a live
  server). Wired as `blockTicks`'s predicate. This is what makes vanilla a genuine comparison
  baseline at all for this class of mechanic.
- **The actual cleanse:** `FallingBlock.onPlace`/`updateShape`, under
  `-Dlattice.fallingBlockCarved`, call `LatticeServer.stageFallingBlockSchedule(...)` instead of
  `level.scheduleTick(...)`/`ticks.scheduleTick(...)` — vanilla's `LevelTicks` never learns about
  the position, so `FallingBlock.tick()` is never invoked by vanilla for it.
  `FallingBlockFxSystem` (new, `ecs/`, `Phase.BLOCK_FX`, opaque access) is registered per region,
  holding that region's `pendingFalls`/`resolvedFalls` lists (constructor-injected, mirroring
  `BlockCopySystem`'s style): each tick it decrements every pending entry's delay and, on reaching
  zero, re-checks eligibility against the **frozen** `RegionBlockSnapshot` (not a live `Level`) —
  narrowed to "is the position below air" (`blockStateId == 0`); vanilla's full `isFree` (air,
  fire, liquid, replaceable) is out of scope, `BlockSource` stays MC-free by design (§2.1). Host
  side (`LatticeServer.applyFallingBlockFalls`, called from `applyToMC` alongside
  `applyBlockWrites`) calls the real `FallingBlockEntity.fall(level, pos, state)` for each
  resolved fall — bundles both the block mutation and the entity spawn in one vanilla-identical
  call — then syncs every region's `blockSnapshots[]` (block state is logically global, same
  reasoning as `applyBlockWrites`).

**A third bug, caught by the fail-first gate itself (not advisor):** first replayDiff attempt
mismatched from tick 2 onward. `hashVerbose` showed both runs' `FallingBlockEntity` (id=14)
appearing at the same tick, but vanilla already had one tick of gravity applied
(`y=-59.04, vy=-0.0392`) while carved was still at exact spawn (`y=-59.0, vy=0`). Root cause:
vanilla's `blockTicks.tick()` fires (creating the entity) **before** that same tick's entity-tick
pass, inside `ServerLevel.tick()` — so a freshly-spawned `FallingBlockEntity` gets its own gravity
tick the same tick it's created. Lattice's resolution happens *after* `coordinator.tick()`, i.e.
after this tick's entity-tick pass (the harness's manual loop) already ran — the entity would
permanently lag vanilla by exactly one tick of physics, forever (not a converging error). Fixed by
manually invoking `serverLevel.tickNonPassenger(entity)` once, immediately after
`FallingBlockEntity.fall(...)` creates it — reproducing the tick it conceptually already "had" from
vanilla's perspective. Verified the arithmetic by hand (gravity −0.04, then ×0.98 drag) before
applying: matches vanilla's observed values exactly. Confirmed via hashVerbose, then replayDiff
PASS.

**A fourth bug, caught by advisor review after the gate was already green (fixture-masked, not
gate-visible):** vanilla's `LevelChunkTicks.schedule` dedups by `(type, pos)`
(`ticksPerPosition`, a `Set` keyed on `ScheduledTick.UNIQUE_TICK_HASH`) — a second `scheduleTick`
call for a position already pending is a silent no-op, first-scheduled wins.
`stageFallingBlockSchedule` unconditionally appended, with no such guard. The cactus fixture's own
SAND block (placed, then CACTUS placed on top of it — a neighbor change) fires **both**
`onPlace` and `updateShape`, staging two `PendingFall` entries for the same position; confirmed via
a temporary debug log (`pendingSizeBefore=1` on the second call for the same `(x,y,z)`). The gate
stayed green throughout because that particular position's below-block is solid (never eligible to
fall), so the duplicate silently never resolved — a real divergence hidden by the specific fixture,
exactly the "loaded ≠ load-bearing" trap this project has hit before. Fixed with a linear
dedup-by-position scan in `stageFallingBlockSchedule` (mirrors vanilla's first-wins semantics).
Re-verified: default 30-tick and `-Dlattice.regions=4 -Dlattice.schedCores=4` gates both still
PASS after the fix.

**Honest scope:**
- Eligibility narrowed to "air below," not vanilla's full `isFree` (fire/liquid/replaceable
  variants unmodeled).
- No cross-region firing-order proof attempted — advisor explicitly de-scoped this ("no
  concurrency theater"): Phase 6 (Oracles 6/7) already proved position-sorted + multi-region
  parallel drain for synthetic payloads; a second real mechanic re-proving the same generic
  property adds nothing that a shared-list race wouldn't fake. What's new and load-bearing here is
  narrower and different: Lattice genuinely owns the fire decision for a real vanilla mechanic,
  verified by suppression (no double-fire) and by fail-first/fixed vanilla parity.
- The neighbor-update cascade case (a vertical block stack, where the bottom block falling
  retriggers the one above via `updateShape`) is explicitly NOT attempted — that's the
  synchronous-cascade "redstone wall" the design doc already flags as unsolved, not a small
  extension of this slice.

**Gate results:** all 13 session-57 gates + both session-58 lifecycle gates re-verified green
(the `ServerLevel` predicate change is always-on under `-Dlattice.tickLimit`, so it touches every
existing gate — specifically checked the cactus fixture's own SAND block, which also now
genuinely fires its scheduled tick but correctly stays put since its below-block is solid). New
gates: `replayDiff -Dlattice.fallingBlockScenario=true -Dlattice.fallingBlockCarved=true`
(10-tick and default 30-tick) PASS; `-Dlattice.regions=4 -Dlattice.schedCores=4` variant PASS (no
regression under concurrency, not the primary proof). 4 new `FallingBlockFxSystemTest` unit
tests. 196 tests total.

**Files changed:** `work/server/net/minecraft/world/level/block/FallingBlock.java` (patch),
`work/server/net/minecraft/server/level/ServerLevel.java` (patch, new
`latticeShouldTickPosition`), `work/server/net/minecraft/server/MinecraftServer.java` (patch,
scenario fixture), `patches/server/0033-*.patch`, `build.gradle.kts` (added `FallingBlock.java` +
`ServerLevel.java` to `patchedMcSourceSet` — they weren't included, so the `FallingBlock.java`
patch would not have compiled in at all; also the two-allowlist wiring for the new flags),
`ecs/PendingFall.java`, `ecs/ResolvedFall.java`, `ecs/FallingBlockFxSystem.java` (new),
`ecs/FallingBlockFxSystemTest.java` (new), `LatticeServer.java` (`FALLING_BLOCK_CARVED`,
per-region queues, `stageFallingBlockSchedule`, `applyFallingBlockFalls`).

---

## 2026-07-19 (session 58) — §2 sub-track C landed: entity lifecycle reconciliation

**Context:** user asked for the project's honest trajectory toward an actual mod loader (still
zero mod-loader code after 7 weeks / 109 commits) and, given the estimate, explicitly chose to
keep cleansing rather than start the mod loader early or cut scope. Advisor confirmed sub-track C
(entity lifecycle ownership) over D (real vanilla mechanics on the §2.5 queue) — a contained
authority-flip in the same family as B's seed-once flip, not an open-ended swamp.

**The gap:** `LatticeServer.syncFromMC` registers every MC-reported entity into its region's
`ComponentStore` (`stores[regionFor(id)].spawn(id)`), but nothing ever reconciled the other
direction — an id MC stops reporting (player pickup, fire death, projectile impact, any vanilla
mechanic Lattice doesn't model) stayed in the store forever. `kill()` was only ever called from
three specific carved paths (`Despawn`, `MergeDissolved`, the void y-bound check) — anything else
left a permanent "ghost" entry. `ComponentStore.query()` (used by, e.g., `MergeSystem.resolve`)
scans the *entire* store, not just MC-present entities, so a ghost keeps participating in systems
that shouldn't see it.

**Fail-first fixture (`-Dlattice.lifecycleScenario`):** two stationary STONE items, S (spawned
first, lower id) and G (spawned second, higher id), 0.3 apart — both permanently at rest so their
relative position needs no trajectory prediction (unlike the moving-item oracles, which need
friction-decay math). G is discarded directly at tick 5, identically in both vanilla and carved
runs, standing in for "any MC-side removal Lattice doesn't model" — the specific cause is
irrelevant to the invariant under test. Both items are tied at count=1: `MergeSystem`'s tie-break
rule has "other" (the higher-id entity found by the scanner) absorb, so if G is never cleaned up,
S — the scanner, real and still alive — loses the tie-break to a phantom and gets erroneously
`discard()`ed from the carved world the moment its stationary-item cadence reaches its first
scan-eligible tick (tick 40 — unmoved items scan every 40th tick per
`MergeSystem.advanceCadenceAndCheckEligible`). Needed `-PlatticeTickLimit=45` (default 30) to
reach that tick. Verified fail-first empirically before any fix: `replayDiff` mismatched starting
tick 41; `-Dlattice.hashVerbose=true` confirmed entity id=14 (S) present in vanilla's tick-40
dump, missing from carved's — the predicted mechanism, not a coincidental divergence.

**Gotcha:** the fixture initially passed vacuously — `lattice.lifecycleScenario` wasn't in
`runServer`'s `-D` forwarding allowlist (a *second*, separate allowlist from the one
`replayDiff`'s `scenarioArgs` builds; the project has one per task, see CLAUDE.md/HANDOFF.md
"Gradle property forwarding pattern"). Added it there before the fixture actually exercised
anything — a reminder to check both allowlists whenever a new `-Dlattice.*` scenario flag is
added, not just the `replayDiff`-side one.

**The fix:** `LatticeServer.reconcileEntityLifecycle(Set<Long> liveIds)` — new package-private
method (mirrors `syncEntity`'s testability rationale), called from `syncFromMC` right after the
first entity-collection pass, before the seed-once second pass. Sweeps every region's
`stores[i].entityIds()` and `kill()`s any id not in this tick's live MC set. Minimal, scoped
exactly to what the failing test demanded — no rewrite of the three existing explicit `kill()`
call sites (still correct, now redundant-but-harmless).

**Swap-test discipline applied:** confirmed the new `-Dlattice.regions=2` variant of the gate is
actually load-bearing (not just present) by temporarily sweeping only region 0
(`for (int i = 0; i < 1; i++)`) — the gate FAILED as expected, then reverted to the correct
`numRegions` sweep before commit.

**Gate results (session 58):**

| Command | Result |
|---|---|
| `./gradlew test` | 192 tests GREEN (189 + 3 new `reconcileEntityLifecycle` tests) |
| `./gradlew replayDiff` (all 12 pre-existing non-lifecycle gates from session 57) | PASS 30/30, no regressions |
| `./gradlew replayDiff -Dlattice.mergeCarved=true -Dlattice.lifecycleScenario=true -PlatticeTickLimit=45` | FAIL before the fix (mismatch from tick 41) — PASS 45/45 after |
| `./gradlew replayDiff -Dlattice.mergeCarved=true -Dlattice.lifecycleScenario=true -PlatticeTickLimit=45 -Dlattice.regions=2` | PASS 45/45 after the fix; FAILED under the deliberate region-0-only swap-test |

**Files changed:** `work/server/net/minecraft/server/MinecraftServer.java` (fixture, patch
`0032`), `build.gradle.kts` (two `-D` forwarding allowlists), `LatticeServer.java`
(`reconcileEntityLifecycle`), `LatticeServerTest.java` (3 new tests).

**Honest scope:** the three existing explicit `kill()` call sites are untouched — this closes the
*general* gap (anything else) but doesn't refactor the specific-case call sites into using the
general mechanism instead. That's a harmless simplification opportunity, not a correctness gap,
and out of scope for this increment.

---

## 2026-07-19 (session 57) — §2.1 step 3 landed: narrower blocker than session 56 assumed

**Context:** session 56 (same day, previous entry below) rejected §2.1 step 3 ("stop re-syncing
already-owned block sections from `Level`") because the plain `replayDiff` gate regressed, and
filed it under "Deep §2 cleanse sub-track D (§2.5 scheduled-tick/block-update queues) — NOT
STARTED, load-bearing prerequisite." Before resuming that work, re-examined the actual regression
and found the "D — NOT STARTED" framing wrong on two counts.

**Correction 1 — sub-track D's mechanism already exists.** The generic §2.5 machinery (region-owned
update queue, phase-drained via `BLOCK_FX`, position-deterministic firing order, partition hook)
was built and proven with a synthetic oracle (`BlockFxSystem`/`HeatLevel`/
`ConnectedComponentPartitioner`) in historical commits `3b2ef1e`/`bd9c44a`/`928d1fb` — "Phase 6" —
well before session 55. What's actually missing is real vanilla block-mutators (explosions,
growth, fluids, fire, redstone, pistons) ported onto that machinery. That's still real,
multi-session work, but it's narrower than "not started."

**Correction 2 — session 56's actual blocker wasn't a vanilla mechanic at all.** The thing that
broke the plain gate was patch `0021`'s tick-5 guard: `if (!BLOCK_WRITE_CARVED && tickCount==5)
ow.setBlock(8,-61,8,ICE)`. This is a hand-written oracle-scenario fixture, not redstone/fluids/
growth. It exists because the plain gate's "vanilla" process runs with zero carve flags at all —
`syncFromMC`/`applyToMC` never execute there, so there is no `Commit` pipeline to route a write
through, and the raw `level.setBlock` call is the only option. The "carved" process in the plain
gate, however, *does* run the full ECS pipeline (`MOVEMENT_CARVED` etc. are always set by
`build.gradle.kts`'s `captureHashes("carved", ...)`) — it just wasn't using it for this one write,
because `BlockCopySystem` was gated behind `BLOCK_WRITE_CARVED` specifically rather than "any carve
active." That's a scenario-fixture wiring gap, not a missing engine mechanism.

### The fix

1. **`LatticeServer.RUNS_ECS_PIPELINE`** — new `static final boolean`, the OR of `MOVEMENT_CARVED |
   AGE_CARVED | PICKUP_CARVED | HEALTH_CARVED | BLOCK_WRITE_CARVED`. Single source of truth for
   "does this process have a live `Commit` pipeline at all," replacing three independently
   hand-copied OR chains (two in the MC patch's `syncFromMC`/`applyToMC` gates, one implicitly in
   the vanilla-fallback condition).
2. **`BlockCopySystem` registered whenever `RUNS_ECS_PIPELINE`**, not only `BLOCK_WRITE_CARVED`.
   `BLOCK_WRITE_CARVED` still exists as the flag for the feature explicitly under test;
   `RUNS_ECS_PIPELINE` broadens registration so every carved-mode process gets this write through
   `Commit`, never the raw fallback.
3. **Patch `0021`'s guard condition** changed from `!BLOCK_WRITE_CARVED` to
   `!RUNS_ECS_PIPELINE` — the raw fallback now fires only in a process with no `Commit` pipeline
   at all (regenerated as new patch `0031`; `0021` itself untouched, per the project's
   commit-in-`work/server`-then-`rebuildPatches` convention).
4. **`RegionBlockSnapshot.adoptCapturedSection`** (`sections.putIfAbsent`) — session 56's step 3,
   re-applied unchanged.

### A second gap found mid-verification: cross-region snapshot propagation

Testing `-Dlattice.regions=2` (both with and without `dynamicSplitMerge`) surfaced a second,
independent bug: `applyBlockWrites` applied each staged write to `blockSnapshots[i]` where `i` is
the *staging* region's index only. Block state is logically global — under the static
`entityId % numRegions` partition every region independently captures the same single-chunk
scenario's chunk into its own snapshot. Once step 3 stops re-syncing owned sections, a region
other than the writer's would own the target section already and never see the write again.
Fixed by having `applyBlockWrites` apply every write to **every** region's `blockSnapshots[ri]`,
not just the writer's — simpler than standing up the full §2.8 cross-region deferred-message path
for this case, and sufficient because block state doesn't need per-region isolation the way entity
components do. Diagnosed via the `[LatticeV]` per-entity dumps (`-Dlattice.hashVerbose=true`),
comparing vanilla vs. carved velocity sequences tick-by-tick until the point of divergence.

### Honest finding: the integration gate no longer discriminates step 3 on its own

Standing discipline (session 55): "a loaded/present check proves a fixture exists, not that the
mechanism under test is load-bearing." Applied it here: swapped `adoptCapturedSection`'s
`putIfAbsent` for a plain `put` (i.e., reverted step 3 while keeping fixes 1–3 above) and reran
the plain gate and the `regions=2`/`dynamicSplitMerge` gate. **Both still passed.** This means the
full `replayDiff` matrix, as currently constituted, no longer exercises the clobber-guard either
way — a direct consequence of fixes 1–3 closing the loop: the only block mutation in any carved
scenario is now fully `Commit`-native and keeps `Level` and every owned snapshot self-consistent
at write time, so there is currently no live scenario where a stale re-sync could diverge from
owned data. The clobber-guard itself is still directly unit-tested (`adoptCapturedSection_*` in
`RegionBlockSnapshotOwnershipTest`, via reflection, independent of any server). Restored
`putIfAbsent` (the correct production semantics) before committing. **Implication for future
work:** the first thing that will make step 3 live-discriminating again at the integration level
is a genuinely external `Level` mutation outside `Commit` — i.e., real progress on sub-track D
(porting an actual vanilla mechanic) or a mod hook that isn't `Commit`-routed. Don't mistake "the
full gate matrix is green" for "step 3 is exercised" without rechecking this when that day comes.

### Gate results (full matrix, all PASS 30/30)

| Command | Result |
|---|---|
| `./gradlew test` | 189 tests GREEN (187 + 2 re-added ownership tests) |
| `./gradlew replayDiff` | PASS 30/30 — the gate that regressed in session 56 |
| `./gradlew replayDiff -Dlattice.blockWriteCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=2` | PASS 30/30 — new isolation gate added during diagnosis; FAILED before the cross-region propagation fix |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 — FAILED before the cross-region propagation fix |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.coordCores=2` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true` | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 |

### Files changed

- `work/server/net/minecraft/server/MinecraftServer.java` (commit `0a80725d` inside `work/server`)
  → regenerated as `patches/server/0031-*.patch`.
- `src/main/java/io/github/mainulf/lattice/LatticeServer.java` — `RUNS_ECS_PIPELINE`,
  `BlockCopySystem` registration condition, `applyBlockWrites` cross-region propagation,
  `BLOCK_WRITE_CARVED` javadoc corrected (stale y=64 coordinates → real y=-61).
- `src/main/java/io/github/mainulf/lattice/RegionBlockSnapshot.java` — `adoptCapturedSection`
  (step 3), re-applied.
- `src/test/java/io/github/mainulf/lattice/RegionBlockSnapshotOwnershipTest.java` — two
  discriminator tests re-added.

---

## 2026-07-19 — Deep §2 cleanse, first attempt: block-storage step 3 rejected; scope decomposed

**Context:** HANDOFF (session 55) named "Deep §2 cleanse: dissolve Level, real entity SoA columns
from MC, PalettedContainer per region fully owned" as the next item, estimated 10–20 sessions with
no further breakdown. This session's goal was to make one concrete, gated increment of it, following
the same 4b.0 discipline as every prior increment.

### What was tried: §2.1 "step 3" — stop re-syncing already-owned block sections from Level

Step 2 (session ~49) made `RegionBlockSnapshot.beginTick()` preserve owned block data instead of
wiping it, but `capture()` — still called every tick for entity-occupied (or, under
`SPATIAL_REGIONS`, all owned) chunks — unconditionally overwrites every non-air section with a
fresh copy from the live `Level`, including sections the engine already owns. The existing code
comment justified this as "safe... idempotent" because `applyBlockWrites` mirrors every engine
write to `Level` before the next capture. The natural next step looked like: make `capture()` skip
sections already present in owned storage (`adoptCapturedSection`, `sections.putIfAbsent`), so the
engine becomes authoritative for a section once captured or written — directly closing the
"PalettedContainer per region fully owned" bullet.

Wrote the fail-first oracle test pair first (per 4b.0): `adoptCapturedSection_doesNotClobberAlready
OwnedSection` (seed ICE into an owned section, hand `adoptCapturedSection` a freshly-read GRASS
section for the same key, assert the owned ICE survives) and its companion proving a *not-yet-owned*
section is still adopted normally. Both compiled only after adding the method — correct 4b.0 failure
mode — and passed once implemented. `./gradlew test` was green (189 = 187 + 2 new).

**`./gradlew replayDiff` (plain gate) then FAILED** — hash sequences diverged starting tick 6, not
in the block-write scenario's own entity (the ICE/GRASS swap at the BlockCopySystem target), but in
entities 2–5's velocity (friction-driven decay), which stand on the same 5-column ICE strip used as
the base 10-item oracle's friction discriminator (DECISIONS.md, 2026-07-12 addendum).

**Root cause, confirmed by instrumentation (temporary debug prints in `capture()` and
`applyBlockWrite`, removed before commit):** the oracle's block-write discriminator is driven by a
**scripted, vanilla-side, non-`Commit` block mutation** — the "vanilla tick-5 guard" (`level.
setBlock(...)` called directly in the MC patch, unconditionally, *not* gated by
`BLOCK_WRITE_CARVED`) that both the plain vanilla run and the plain carved run rely on to place ICE
at tick 5. With `BLOCK_WRITE_CARVED` off (the plain gate's condition), `BlockCopySystem` never runs
and `applyBlockWrite` is never called — the *only* path by which the engine's owned snapshot can
learn about the tick-5 ICE placement is `capture()` re-reading it fresh from `Level` on tick 6.
Skipping re-adoption of an already-owned section made the engine's snapshot permanently blind to
this vanilla-side mutation, so friction for the entities standing on that strip silently went stale
— exactly the class of bug the project's "diff under a deliberate input swap" discipline exists to
catch, this time caught by the full gate matrix before commit rather than by a targeted swap test.

**Decision: reverted the change** (`git checkout --` on all three touched files) rather than special-
case it. The instinct to special-case ("only skip re-adoption for sections nothing vanilla-side ever
touches") does not have a principled boundary today: nothing in the current engine enumerates or
declares *which* block-mutating mechanics are vanilla-owned vs. Commit-owned, so there is no
correct rule to encode short of tracking per-position write provenance — which is real, larger work
(see decomposition below), not a one-line fix.

### Why this matters more than a failed attempt: it re-derives the actual dependency order

The finding sharpens, rather than just re-confirms, the "10–20 session" estimate: **block-storage
step 3 is not an independent engine task that can be done in isolation — it is *downstream* of
porting vanilla's block-mutating mechanics (explosions, growth, fluids, fire spread, redstone,
pistons — §2.5's scope) to `Commit`-based systems.** Until a mechanic is ported, `Level` must stay
the ground truth for the blocks it touches, which means `capture()` must keep re-reading. The
existing bedrock-prefill workaround for TNT (item 2, session 49) *hid* this dependency by removing
the one obvious offender from the base scenario; the tick-5 scripted guard was a second one that
survived. There are certainly more (any future scenario with real fluid flow, growth, or redstone
would hit the same wall). Concretely: **step 3 is not next-in-line; the §2.5 scheduled-tick/
block-update cleanse (or narrower per-mechanic ports) has to happen first**, and step 3 becomes a
trailing cleanup once few-enough vanilla mechanics still touch blocks directly.

### Deep §2 cleanse — decomposed (supersedes the undifferentiated "10–20 sessions" estimate)

| Sub-track | State | Notes |
|---|---|---|
| **A — Block storage ownership (§2.1)** | Step 1 (ownership-based capture) and step 2 (`beginTick` persistence) DONE. Step 3 (stop re-syncing owned sections) BLOCKED — see above; not next-in-line. | Re-attempt only after enough of Sub-track D exists that few/no vanilla mechanics still mutate blocks outside `Commit` in the scenarios being gated. |
| **B — Entity component ownership (§2.3)** | Effectively DONE for every currently-carved component. | `Position`/`Velocity`/`Age`/`PickupDelay`/`FireTicks`/`ItemHealth`/merge-state all use the seed-once authority-flip pattern (`seedXOnce` + `has()` guard) — the engine, not MC, owns them post-seed. Remaining gap is breadth (more components as more reference mods are written), not architecture. |
| **C — Entity lifecycle ownership** | NOT STARTED. | MC's real entity list (`ServerLevel.getAllEntities()`, spawn/despawn) is still authoritative; Lattice mirrors specific components onto existing MC `Entity` objects but does not own spawn/despawn itself. True engine-owned entities would flip this (MC projects from ECS state, not the reverse) — untouched so far, no fail-first test exists yet. |
| **D — Scheduled-tick / block-update queue cleanse (§2.5)** | NOT STARTED. **Load-bearing prerequisite for A step 3**, not independent parallel work. | Design doc's own "honest limit" (§2.5) already flags the redstone fixpoint as unavoidably serial within one network; the achievable engine-mechanism part is the queue/phase plumbing (region-owned scheduled-tick queues, position-deterministic firing order) independent of that limit. |
| **E — Lighting (§2.4), event bus (§2.8)** | NOT STARTED. | Registries (§2.7) already effectively closed (immutable post-bootstrap, enforced by construction). |

**Recommendation for the next session:** pick one of B-lifecycle (Sub-track C) or the scheduled-tick
queue mechanism (Sub-track D) as the next concrete increment — both are genuine engine mechanism
work with a plausible fail-first oracle, unlike A-step-3 which this session showed is not actually
next. Left as an open choice rather than picked here since neither has a discriminating test written
yet (the 4b.0 method says write that first, not the mechanism).

### Gate (unchanged — confirms the revert restored the known-good baseline)

| Command | Result |
|---|---|
| `./gradlew test` | 187 tests GREEN (back to the pre-session count — the 2 trial tests were reverted with the rest) |
| `./gradlew replayDiff` | PASS 30/30 |

### Files changed

None in the final state — the attempted change (`RegionBlockSnapshot.java`, `LatticeServer.java`,
`RegionBlockSnapshotOwnershipTest.java`) was fully reverted via `git checkout --`. This entry exists
because the *finding* is worth keeping even though no code shipped.

---

## 2026-07-12 — Density-driven split/merge policy (increment b), decoupled from the multi-chunk oracle

**Context:** Increment (a) (same date, entry below) lifted the single-loaded-chunk constraint.
The remaining half of "fuller split/merge policy + multi-chunk oracle" was a genuinely
density-triggered `SplitMergePolicy`, replacing `DYNAMIC_SPLIT_MERGE`'s existing tick-10/tick-20
scripted demo. The natural instinct was to build it on top of (a) — a real chunk-density signal,
using `-Dlattice.spatialRegions` for chunk-owned regions and the multi-chunk scenario for genuine
spatial skew.

**Advisor review before implementing rejected that composition**, and a one-run empirical check
confirmed why: `regionForChunk` is `hash mod numRegions`, a `final` static function with no
awareness of live topology changes. `-Dlattice.dynamicSplitMerge=true -Dlattice.spatialRegions=true
-Dlattice.regions=2` was run as a confirmation — it happened to PASS, but only because the existing
single-chunk scenario puts every entity in one chunk, so `repartitionBySpatialChunk`'s auto-drive
(which runs every tick, after `applyToMC`, unconditionally reassigning entities back to their
chunk-hash-owned region) trivially agreed with wherever the policy just moved them. With real
cross-chunk spatial spread (the (a) scenario), the same composition would either throw
("unregistered region id" when `repartitionBySpatialChunk`'s assigner targets a region the merge
just dissolved) or silently undo the policy's split/merge on the very next tick — two mechanisms
with overlapping, uncoordinated authority over region assignment.

**Decision: decouple.** What the gate actually protects — a topology change driven by
*runtime-observed state* (not a scripted tick) is result-neutral — doesn't require the observed
signal to be spatial/chunk-based; a hash-only oracle can't tell the difference and doesn't need to.
"Chunk-density" in the roadmap item's name is narrative; the load-bearing thing is a *real,
non-scripted* trigger. So (b) keeps the existing `DYNAMIC_SPLIT_MERGE` shape exactly
(`-Dlattice.dynamicSplitMerge`, `numRegions=2`, id-parity split predicate, **no**
`-Dlattice.spatialRegions`, runs on the original single-chunk scenario) and changes only the
*trigger*: region entity counts crossing thresholds, instead of `dynamicPolicyTick >= 10/20`.

**Why they don't compose is itself the documented finding**, not a bug to fix this session: unifying
`regionForChunk` with live split/merge topology (so chunk ownership and dynamic policy share one
authority) is real future work, scoped out explicitly rather than attempted here.

**Thresholds, chosen from real observed data, not guessed:** instrumented the existing scripted
policy's lambda with a temporary count-logging line and ran it against the real 30-tick oracle
scenario (`-PlatticeMoveCarve -PlatticeAgeCarve -PlatticePickupCarve -PlatticeFireCarve
-PlatticeHealthCarve`, matching what the replayDiff harness always passes to a "carved" run).
Observed: 13 entities at tick 1 (6/7 split id%2), drops to 12 (6/6) after the TNT/bomb explosion
(tick 2, visible by tick 6), stays flat through the old scripted merge/split window (ticks 10–20,
now removed), then drops to 9 (5/4) after the near-death items (ids 1,2,3; age≥6000) expire at
tick 25. `MERGE_LOW_THRESHOLD=4`: region 1 hits exactly 4 at tick 26 → merge fires (region1→region0,
consolidated count 9). `SPLIT_HIGH_THRESHOLD=8`: the merged region 0's count (9) already exceeds it
the very next tick → split fires at tick 27. Both are real threshold crossings driven by scenario
despawn dynamics, not numbers picked to match a schedule.

**Honest scope (documented in `DYNAMIC_SPLIT_MERGE`'s javadoc, not glossed over):** the *trigger*
is density-driven; the *partition* within a split is still `entityId % 2` —
`SplitMergePolicy.decide` receives only a count snapshot, no store/position access, so a
spatially-coherent split isn't expressible through this hook without a larger interface change.
Not attempted this session.

**Verifiability (per the (a) addendum's new discipline — don't trust a pass without visible
causality):** each firing decision now logs the observed count that triggered it. Confirmed in
`carved.log`:
```
[Lattice] density split/merge: MERGE fired at tick=26 region1Count=4 (threshold=4)
[Lattice] density split/merge: SPLIT fired at tick=27 region0Count=9 (threshold=8)
```
Both are genuine crossings (not vacuous — the policy does nothing on ticks where the threshold
isn't yet met, as confirmed by the merge not firing before tick 26 despite region-1 hovering at 6–7
for the first 20 ticks).

**Decision logic unit-tested cheaply, per advisor's guidance to keep it off the live oracle:**
`densityMergeShouldFire`/`densitySplitShouldFire` extracted as static package-visible methods
(pure functions over `Map<Long,Long>` + boolean flags) specifically so they're testable without a
live `LatticeServer` or MC bootstrap — `DYNAMIC_SPLIT_MERGE` itself is a `static final` baked in at
class load from a system property, so the *installed* policy can't be toggled per-test. 10 new
tests in `LatticeServerTest` cover: no-fire above threshold, fire at/below threshold, no-refire
once already fired, no-fire with the counterpart region absent/present in the wrong state.

**Gate:**

| Command | Result |
|---|---|
| `./gradlew test` | 187 tests GREEN (177 + 10 new `densityMerge`/`densitySplit` unit tests) |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 (same command as before — behavior changed, gate command didn't) |
| `./gradlew replayDiff` (plain, spot-check) | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` (spot-check) | PASS 30/30 |
| Confirmation run: `-Dlattice.dynamicSplitMerge=true -Dlattice.spatialRegions=true -Dlattice.regions=2` | PASS, but vacuously (single-chunk scenario — see Context) — this is why (b) does NOT combine the two flags |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.coordCores=2` | PASS 30/30 — schedule-invariance check for the new determinism surface (see addendum below) |

### Addendum (same session) — schedule-invariance of the count-driven trigger, checked not argued

The original tick-scripted trigger (`dynamicPolicyTick >= 10/20`) was trivially schedule-invariant
— a tick counter doesn't depend on thread arrival order. Replacing it with
`entityCountByRegion` crossings introduces a genuinely new determinism surface: the trigger now
depends on *data* read at the post-barrier snapshot, not a monotonic counter. A second advisor
pass flagged this was argued ("the coordinator consults the policy after the barrier, so I expect
this is fine") but never actually run under concurrency — exactly the kind of claim this project
gates rather than reasons about.

Ran `-Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 -Dlattice.coordCores=2` (both regions
tick concurrently on separate threads, stressing the barrier→count-snapshot path). Confirmed two
things, not just the PASS: (1) hash stays flat 30/30, and (2) MERGE/SPLIT still fire at the
*identical* ticks (26, 27) with the *identical* observed counts (region1Count=4, region0Count=9)
as the single-threaded run. The count snapshot is genuinely schedule-invariant.

**Non-blocking note, recorded so a future reader doesn't "fix" this by accident:** keying the
merge off the tick-25 near-death-item despawn (rather than the earlier tick-2 TNT/bomb explosion
drop) means both transitions land at ticks 26/27 — the merged single-region state exists for only
one tick before the re-split, leaving ticks 28–30 (3 ticks) to exercise the post-resplit state.
Both transitions are still proven neutral, but the window is deliberately tight, a consequence of
which despawn event was keyed on. If this ever needs a wider window, re-derive thresholds from
fresh instrumented counts (per the method above) rather than hand-tuning the constants.

### Files changed

| File | Change |
|---|---|
| `LatticeServer.java` | `DYNAMIC_SPLIT_MERGE` policy trigger replaced (tick-scripted → count-threshold); `MERGE_LOW_THRESHOLD`/`SPLIT_HIGH_THRESHOLD` constants; `densityMergeShouldFire`/`densitySplitShouldFire` extracted as testable static methods; firing decisions now logged with observed count |
| `LatticeServerTest.java` | 10 new tests for the extracted decision-logic methods |

---

## 2026-07-12 — Multi-chunk oracle: lift the single-loaded-chunk constraint (increment a)

**Context:** HANDOFF's next-priority item is "fuller split/merge policy + multi-chunk oracle —
lift the single-loaded-chunk constraint so a chunk-density-driven policy can be gated." Every
existing oracle fixture was confined to chunk 0 (the spawn chunk, loaded via a `PLAYER_LOADING`
ticket at radius 0 + a synchronous `getChunk(...,FULL,true)` wait); that was a hard CLAUDE.md
invariant. A real chunk-density-driven `SplitMergePolicy` needs entities spread across multiple
*genuinely* loaded chunks to have any density to react to — the existing `DYNAMIC_SPLIT_MERGE`
policy is scripted by tick number and entity-id parity precisely because no second chunk existed
to key off of.

Advisor review before implementing flagged the real risk: bumping the `PLAYER_LOADING` ticket
radius loads an interior chunk at FULL but an outer ring at sub-FULL status, and the existing
item-4 FULL-filter invariant (patch 0024, `latticeVisibleChunkKeys()` only returns
`isOrAfter(FullChunkStatus.FULL)` chunks) means an oracle entity placed in a sub-FULL chunk would
silently fail to be captured — a carve/vanilla divergence disguised as a chunk-loading bug, not a
snapshot-capture bug. Recommendation: don't bump radius — replicate the existing two-step
(ticket + synchronous `getChunk(FULL,true)`) for each additional chunk, and log/verify FULL status
explicitly rather than assuming the ticket alone guarantees it.

Also flagged: build the increment in two commits, not one. (a) multi-chunk loading + snapshot
capture, proven against the *existing* static hash partition (`regionForChunk`) with no policy
change — this is where the real risk lives. (b) the density-driven policy itself, on top of (a).
This entry is (a) only.

**Decision:** `-Dlattice.multiChunkScenario` (new flag, forwarded to both vanilla and carved
replayDiff runs alongside `lattice.mergeScenario`) loads a second chunk at `(spawnChunk.x(),
spawnChunk.z()+1)` — deliberately the *north* neighbour, not east — using the identical
ticket-then-synchronous-FULL-wait pattern the spawn chunk already uses, then places an ICE block
+ a moving STONE item in it (same ice-friction discriminator pattern as items 0–4). FULL status is
checked directly via `latticeVisibleChunkKeys().contains(pack(cx,cz))` and logged — not assumed.

The north-neighbour choice is not arbitrary: `regionForChunk`'s hash was checked offline
(`RegionForChunkCalc` scratch calc) across `numRegions=1..8`, and at `numRegions=4` (the standard
multi-region gate) chunk `(0,0)` maps to region 0 while chunk `(0,1)` maps to region 2 — so the
`-Dlattice.regions=4 -Dlattice.schedCores=4` gate genuinely exercises a cross-chunk-region
boundary for the new item, not a same-region coincidence. (East neighbour `(1,0)` collides with
`(0,0)` at `numRegions=4` — checked and rejected for that reason.)

**What this IS NOT:** no new split/merge policy — `regionForChunk`'s existing static hash
partition owns both chunks throughout the run. No proof that region *routing* specifically (as
opposed to entity-id-based routing) placed the item correctly — by §1.6 design, results must be
identical regardless of which region owns an entity, so a hash-only oracle cannot and should not
distinguish "chunk-routed to region 2" from "id-routed to some other region 2" as long as the
result matches vanilla. What IS proven: a second, non-spawn, genuinely-FULL-loaded chunk's blocks
are captured correctly into whichever region owns it (if capture failed, carved would compute
wrong friction from a missing/default block while vanilla — reading the real world directly —
would not, causing a real divergence; none occurred).

**Gate:**

| Command | Result |
|---|---|
| `./gradlew test` | 177 tests GREEN (unchanged — no `src/` engine code touched) |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true` | PASS 30/30 (new) |
| `./gradlew replayDiff -Dlattice.multiChunkScenario=true -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (new — cross-chunk-region boundary) |
| `./gradlew replayDiff` (plain, spot-check) | PASS 30/30 |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` (spot-check, shares the edited `scenarioArgs` forwarding code) | PASS 30/30 |

### Addendum (same session) — the ICE placement was an inert discriminator; fixed

A second advisor review, prompted specifically because "FULL=true" only proves the chunk *loaded*,
not that the carved capture path was *exercised*, asked the obvious follow-up question this entry
had skipped: is the ICE block under the second-chunk item actually load-bearing for the hash, or
would a total capture miss (falling back to whatever default the uncaptured path returns) pass
vacuously because the fallback happens to match anyway?

Checked directly: swapped the single ICE block for `GRASS_BLOCK` and re-ran the carved hash
sequence. **Byte-identical to the ICE run, in both vanilla and carved.** The item (vx=1.0) moves
off the single placed column before its first friction sample — it was never resting on the block
being tested at all. This was a scenario-geometry bug, not a capture-path bug: the original
10-item scenario avoids it by placing ICE across a 5-column strip (covering items 0–4's spawn
positions collectively), but the new second-chunk item only got one column.

**Fix:** widened the second-chunk item's block placement to the same 5-column-strip pattern.
Re-ran the ICE-vs-GRASS_BLOCK swap: carved hash sequences now diverge starting tick 2 (confirmed
the block choice is load-bearing), and each variant (ICE, GRASS_BLOCK) independently matches its
own vanilla run. Restored ICE (the real oracle state) and re-verified both multi-chunk gates GREEN
(1 region and 4 regions), plus a plain-gate spot-check.

**New discipline note for future oracle scenarios in this codebase:** a `FullChunkStatus.FULL` /
"entity is present" check proves the fixture *loaded*; it does not prove the specific mechanism
under test is *load-bearing*. Always run the swap-the-input-and-diff-the-carved-output check (not
just vanilla-vs-carved, which can pass vacuously on both sides of a dead code path) before trusting
a new discriminator.

### Files changed (addendum)

| File | Change |
|---|---|
| `work/server/.../MinecraftServer.java` (patch 0030) | second-chunk item's friction block widened from 1 column to a 5-column strip |

Both logs show `[Lattice] multi-chunk scenario: second chunk [0, 1] FULL=true` and identical
`spawned=14 visible=13` counts, confirming the FULL-load path actually ran (not vacuously skipped)
and produced symmetric entity sets in both runs.

**Invariant updated:** CLAUDE.md's "all oracle items must stay within chunk 0" is now "must stay
within a chunk actually loaded to `FullChunkStatus.FULL`" — chunk 0 by default, plus chunk (0,1)
under `-Dlattice.multiChunkScenario`.

### Files changed

| File | Change |
|---|---|
| `work/server/.../MinecraftServer.java` (patch 0029) | `latticeInitScenario()`: load+verify a second FULL chunk under `-Dlattice.multiChunkScenario`, spawn a discriminating ICE-friction item in it |
| `build.gradle.kts` | forward `lattice.multiChunkScenario` in `runServer`'s flag list and `replayDiff`'s `scenarioArgs` (both runs) |
| `CLAUDE.md` | chunk-0-only invariant rewritten to a FULL-status invariant |

---

## 2026-07-11 — PocBenchmark sweep config reproducible via `-Dlattice.*` flags

**Context:** HANDOFF (session 53) noted the wider §5 PoC sweep (`poc-singleregion.csv` 4→8 rows,
`poc-multiregion.csv` 5→13 rows) was collected by editing `PocBenchmark`'s package-private
`CORE_COUNTS`/`REGIONS`/multi-region config arrays directly and recompiling — not reproducible
from a clean checkout without a code change.

**Decision:** `CORE_COUNTS`, `REGIONS`, and the multi-region `(coordA, schedB)` config list are
now parsed from `-Dlattice.pocCoreCounts` (e.g. `1,2,3,4,6,8,12,16`), `-Dlattice.pocRegions`, and
`-Dlattice.pocMultiRegionConfigs` (e.g. `1:1,4:1,1:4,4:2,2:4,4:4,8:2`), each falling back to the
original hardcoded values when absent — so `./gradlew runPocBenchmark` with no flags is behaviour-
identical to before, and the wider sweep is reproducible as a command line, not a diff. Forwarded
through `build.gradle.kts`'s `runPocBenchmark` task alongside the existing `lattice.pocEntities`.
`DeterminismHarness.replay(scene).at(1).at(2).at(4).at(8)` (the fixed flat-line correctness check,
distinct from the MSPT sweep breadth) is intentionally left hardcoded — it's a baseline oracle,
not a sweep parameter.

**Gate:** 177 tests unaffected (no test references the now-configurable fields). Smoke-tested
`runPocBenchmark -Dlattice.pocEntities=200 -Dlattice.pocCoreCounts=1,2,3 -Dlattice.pocRegions=2
-Dlattice.pocMultiRegionConfigs=1:1,2:1,1:2` — correct core counts, region count, and config pairs
in the output; partition-invariance and flat-line checks both PASS.

### Files changed

| File | Change |
|---|---|
| `ecs/PocBenchmark.java` | `CORE_COUNTS`/`REGIONS`/`MULTI_REGION_CONFIGS` parsed from system properties with hardcoded fallbacks; `parseIntList`/`parsePairList` helpers |
| `build.gradle.kts` | `runPocBenchmark` forwards `lattice.pocCoreCounts`/`lattice.pocRegions`/`lattice.pocMultiRegionConfigs` |

---

## 2026-07-11 — B1 MergeSystem: global same-tick resolver, not a cross-region message bus

**Context:** HANDOFF's "Next steps #1" (session 53) described B1 as "MergeCandidate cross-region
message bus + oracle." Session start found an uncommitted, mid-flight scaffold toward that shape:
a `MERGE_CARVED` flag, `build.gradle.kts` forwarding for `lattice.mergeCarved`/`lattice.mergeScenario`,
a live `mergeScenario` spawn block in `work/server`'s `MinecraftServer.java` (two co-located STONE
items), a vanilla-suppression guard in `ItemEntity.java`, and a unit oracle
(`RegionCoordinatorTest` §16, `merge4b9`) that was *intentionally* red — an intra-region-only stub
demonstrating that cross-regional pairs never merge.

**The message-bus shape cannot pass both gates simultaneously.** Vanilla
`ItemEntity.mergeWithNeighbours()` merges same-tick, synchronously, inside each item's own
`tick()`. The live `mergeScenario` replayDiff gate is single-region (co-regional) and must match
vanilla's same-tick merge to stay bit-identical. The unit 4b.9 oracle demands co-regional and
cross-regional pairs produce identical outcomes (§1.6). Cross-region communication has exactly one
path — `commit.message`/`commit.messageToEntity` — and both are one-tick latency by design (the
2026-06-02 entity-message decision below). A per-region system merging co-regional pairs same-tick
but cross-regional pairs one tick late satisfies neither gate: matching vanilla forces same-tick,
matching §1.6 forces the cross-regional path to be same-tick too, which no per-region system can
do without breaking the one-tick-latency invariant that makes region split/merge outcome-neutral
in the first place.

**Decision:** Resolve merges via a new `RegionCoordinator.MergeResolver` hook — structurally
identical to `SplitMergePolicy` (§1.6-live-gated 2026-06-13, below): consulted once per tick,
after every region has ticked and committed, with direct access to every region's
`ComponentStore` at once. Because it is not region-scoped, its output cannot depend on how
entities are partitioned — §1.6 holds by construction, not by matching latencies. `MergeSystem`
(the concrete resolver, `ecs/MergeSystem.java`) is mechanism-adjacent but is genuinely reference-
mod *policy* (item-merge rules are game behaviour, same classification as movement/health/fire);
the coordinator hook itself (`MergeResolver`, `setMergeResolver`) is the engine mechanism, mirroring
the `SplitMergePolicy`/mechanism-vs-policy split already established for dynamic split/merge.

### What this IS

- **`RegionCoordinator.MergeResolver`** (`ecs/RegionCoordinator.java`) — `@FunctionalInterface
  void resolve(List<ComponentStore> storesByRegion)`, installed via `setMergeResolver`, invoked
  as tick() step 6b (after message routing, before the step-7 SplitMergePolicy check). MC-free.
- **`MergeSystem`** (`ecs/MergeSystem.java`) — the concrete resolver. Collects every entity
  carrying `Position`+`ItemKey`+`StackCount`+`MaxStackSize` across all regions into one globally
  id-sorted view, then replicates vanilla's `mergeWithNeighbours`/`tryToMerge`/`areMergable`
  algorithm: for each scan-eligible entity ("this", id order), scan neighbours ("other", id
  order) within `|dx|<=0.5, dy==0.0, |dz|<=0.5`; equal `ItemKey` + combined count fitting the
  "other" side's `MaxStackSize` merges; strictly-greater count absorbs, tie → "other" absorbs.
  Absorption is always total (see "no-partial-merge" below) — the donor is marked
  `MergeDissolved`, translated to a real MC discard by `LatticeServer.applyToMC` (mirrors
  `Despawn`/`LifetimeSystem`). Also carries `min(age)`/`max(pickupDelay)` from donor to absorber.
- **`MergeCadence`** (`ecs/MergeCadence.java`) — per-entity `(tickCount, prevX, prevY, prevZ)`,
  seeded once at spawn, advanced once per tick by `MergeSystem`. Reproduces vanilla's exact merge
  *timing*: `ItemEntity.tick()` only scans for neighbours when `this.tickCount % rate == 0`
  (`rate` = 2 if the entity crossed an integer block boundary this tick, else 40) — a gate that
  applies only to the scanning entity, never to a found neighbour. **Load-bearing, empirically
  confirmed**: without it the live gate merges one tick early (tick 1, not tick 2) and goes RED;
  see Gate/Discriminator below. Optional — absent (e.g. a unit test that skips seeding it), an
  entity is always scan-eligible, so the unit oracles don't need to model tick cadence.
- **New components** (`ecs/`): `ItemKey` (opaque item-identity hash — registry id + components
  hash, computed once by the MC-aware host, honest-scope collision-tolerant since it's only ever
  compared within a single tick), `StackCount`, `MaxStackSize`, `MergeDissolved` (marker, mirrors
  `Despawn`).
- **`LatticeServer` wiring:** `MERGE_CARVED` added to the syncFromMC seed-once branch condition;
  `seedMergeComponentsOnce` seeds `ItemKey`/`StackCount`/`MaxStackSize`/`MergeCadence` once per
  entity (§2.3-style authority flip — after the first sync, `MergeSystem` owns `StackCount`);
  `applyToMC` writes the resolved `StackCount` back to the MC `ItemStack` (`copyWithCount`) or,
  if `MergeDissolved`, discards the MC entity and kills the ECS entry (mirrors the `Despawn`
  handling immediately above it). Constructor installs `coordinator.setMergeResolver(new
  MergeSystem())` when `MERGE_CARVED`.
- **`work/server` patch** (`ItemEntity.java`): the vanilla merge-trigger guard gains
  `&& !LatticeServer.MERGE_CARVED`, so vanilla's own `mergeWithNeighbours()` is suppressed when
  the carve is active (prevents double-merge). `MinecraftServer.java`: `lattice.mergeScenario`
  spawns two co-located STONE items (count=1 each, vx=1.0, over GRASS, at a z-lane clear of the
  block-write oracle's marker ICE) in **both** vanilla and carved runs.
- **Discovered while reverse-engineering vanilla's tie-break (empirical, not read from source
  alone):** with two items of equal count, `tryToMerge`'s `otherCount < thisCount` check is false
  on a tie, so **"other" always absorbs "this"** — concretely, the *later-iterated* entity
  survives. Confirmed by running the live scenario with `-Dlattice.hashVerbose=true`: entity
  id=14 (spawned/iterated first) is discarded at tick 2; id=15 (spawned second) survives with
  count=2. `MergeSystem` reproduces this by scanning "this" outer-loop in ascending id order
  (id=14 loses to id=15's later position in the same pass) — validated against the live gate, not
  merely plausible by construction.
- **No partial merge:** vanilla's `areMergable` gate (`otherCount + thisCount > otherMax → false`)
  runs *before* any transfer is computed, and for matching item types the absorber's own max
  equals the gate's max — so once the gate passes, the transfer is always total. A first draft of
  `MergeSystem` implemented `merge(toStack, fromStack, 64)`'s partial-fill delta cap as if it
  applied here; a unit test written to exercise it (`merge4b11`) failed with `expected 64 but was
  60`, which is what surfaced that the cap is unreachable via `mergeWithNeighbours` — the dead
  branch was removed rather than "fixed", and the test was converted to assert the actual vanilla
  behaviour (combined-exceeds-max → no merge at all, both entities unchanged).
- **Oracles (`RegionCoordinatorTest` §16, rewritten):** `merge4b9` (co-regional == cross-regional
  hash-flat, now green against the real resolver — supersedes the old red demonstrative stub),
  `merge4b10` (absorber gets combined count, donor marked dissolved), `merge4b11` (combined >
  max → no merge, both survive unchanged — the corrected boundary test above), `merge4b12`
  (equal-count tie: higher id survives — the exact path the live scenario exercises; had zero
  coverage before this was added, on advisor review).

### What this IS NOT (honest scope)

- **Not the `MergeCandidate` message bus HANDOFF originally envisioned.** That shape is
  structurally incapable of satisfying both the live vanilla-parity gate and the §1.6 unit gate
  simultaneously (see Context above) — this isn't a deferred nice-to-have, it's a corrected
  premise.
- **Does not model `ItemEntity.target`** (thrower identity) — every entity is treated as having
  an equal (absent) target. Two items thrown by different players would incorrectly be allowed
  to merge. No current oracle exercises `target`.
- **"Other" is scanned in entity-id order, not vanilla's live spatial-index order.** Validated
  correct for the two-item live oracle (id order reproduces the observed tie-break); a tick with
  three or more mutually-mergeable candidates is not proven bit-identical to vanilla's internal
  iteration order.
- **`ItemKey` is a hash, not a stable dense id** — collisions are possible in principle. Acceptable
  because it is only ever compared for equality within a single tick's resolution, never persisted.

### Invariants established

- **`MergeResolver` is genuinely global — never region-scoped.** A same-tick cross-region
  interaction is only representable outside the per-region compute/commit model; giving a
  `MergeResolver` implementation access to only one region's store would silently reintroduce the
  same-tick-vs-next-tick contradiction this design exists to avoid.
- **`MergeCadence` gating is load-bearing for live vanilla parity, not cosmetic.** Confirmed by
  discriminator: forcing `advanceCadenceAndCheckEligible` to always return `true` turns
  `replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` RED (merges one tick early);
  restoring the real `tickCount % rate` check turns it GREEN. Do not simplify this away.
- **`MergeDissolved` is a marker, not an immediate `ComponentStore.kill()`.** `MergeSystem` runs
  outside any commit protocol (same trust boundary as `mergeRegion`/`splitRegion`) and *could*
  call `kill()` directly, but must not: `LatticeServer.applyToMC` needs to observe the marker to
  know which MC entity to discard, and a store that no longer has the entity can't carry that
  signal. Kill happens in `applyToMC`, after the MC-side discard, exactly like `Despawn`.
- **Production path stays a null-resolver no-op when `MERGE_CARVED` is absent** (carries forward
  the established pattern from `DYNAMIC_SPLIT_MERGE`/`BLOCK_WRITE_CARVED`).

### Gate (lead re-verified)

| Command | Result |
|---|---|
| `./gradlew test` | 177 tests GREEN (173 + 4: merge4b9 rewritten, 4b10/11/12 new) |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true` | PASS 30/30 (new — single-region vanilla-parity gate) |
| `./gradlew replayDiff -Dlattice.mergeScenario=true -Dlattice.mergeCarved=true -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (new — live §1.6 proof: entities 14,15 land in *different* regions under id%4 sharding) |
| `./gradlew replayDiff` / `-Dlattice.spatialRegions=true` / `-Dlattice.blockWriteCarved=true` / `-Dlattice.regions=4 -Dlattice.schedCores=4` / `-Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` / `-Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` | all PASS 30/30 (no regression) |

**Discriminator:** forcing the `MergeCadence` scan-eligibility check to always return `true` turns
the single-region merge gate RED (merge fires at tick 1, not tick 2 as vanilla does); restoring
the real `tickCount % rate` gate turns it GREEN. The `merge4b11` test failure during development
(expected 64, got 60) is a second, independent discriminator: it caught a dead code path (partial
merge) that doesn't exist in real vanilla behaviour before it could ship as a latent bug.

### Files changed

| File | Change |
|---|---|
| `ecs/RegionCoordinator.java` | New: `MergeResolver` functional interface, `setMergeResolver`, tick() step 6b invocation |
| `ecs/MergeSystem.java` | New: the concrete resolver — vanilla-faithful merge algorithm + cadence gate |
| `ecs/MergeCadence.java`, `ecs/ItemKey.java`, `ecs/StackCount.java`, `ecs/MaxStackSize.java`, `ecs/MergeDissolved.java` | New components |
| `LatticeServer.java` | `MERGE_CARVED` added to seed-once branch; `seedMergeComponentsOnce`; `applyToMC` StackCount write-back + MergeDissolved discard/kill; constructor installs `MergeSystem` resolver |
| `RegionCoordinatorTest.java` | §16 rewritten: `merge4b9` (fixed, now green), `merge4b10`/`4b11`/`4b12` (new) |
| `work/server/net/minecraft/world/entity/item/ItemEntity.java` | vanilla merge guard gains `&& !MERGE_CARVED` |
| `work/server/net/minecraft/server/MinecraftServer.java` | `lattice.mergeScenario` spawn block |
| `build.gradle.kts` | forward `lattice.mergeCarved`/`lattice.mergeScenario` (test/runServer/replayDiff) — was already staged uncommitted at session start |

### Addendum (same session) — merge-range check was a centre-distance approximation, not vanilla's AABB overlap

**Found on advisor review after the commit above landed.** The first `MergeSystem.resolve()` gated
candidates on `|dx|<=0.5, |dy|<=0.0, |dz|<=0.5` — a literal reading of
`getBoundingBox().inflate(0.5, 0.0, 0.5)`'s inflate amount, but vanilla's actual test is a
**strict AABB overlap** (`AABB.intersects` uses `<`/`>`, never `<=`) between that inflated box and
the *neighbour's own, non-inflated* box. `EntityType.ITEM` is `sized(0.25F, 0.25F)`, so for two
equal-sized item boxes the overlap condition reduces to a per-axis centre distance strictly less
than `axisSize + inflateAmount`: **`|dx|,|dz| < 0.75`, `|dy| < 0.25`** — not `0.5`/`0.0`. The
original 0.3-apart merge scenario passed either formula (non-discriminating for the range check,
same class of gap as the 2026-06-05 ice-vs-grass flat-world oracle).

**Fix:** widened the merge-scenario items to 0.6 blocks apart (`0.5 < 0.6 < 0.75` — provably
outside the wrong threshold, inside the correct one) and confirmed RED under the un-fixed range
check before fixing it (discriminator, per the 4b.0 method). Corrected `MergeSystem` to use
`MERGE_RANGE_XZ = ITEM_WIDTH + 0.5 = 0.75` and `MERGE_RANGE_Y = ITEM_HEIGHT + 0.0 = 0.25`
(strict `>=` rejection), confirmed GREEN. Hardcoding the item's half-extents in `MergeSystem` is
consistent with it already being the item-specific policy layer.

**Gate:** 177 tests GREEN (unaffected — no unit oracle covered the 0.5–0.75 gap either, since all
of `merge4b9`–`4b12` use 0.3-apart positions, which also happens to pass under both formulas).
All 8 replayDiff configurations PASS 30/30 after the fix, including the widened-spacing merge
scenario at 1 region and across 4 regions.

**Files changed:** `ecs/MergeSystem.java` (range check + constants + javadoc),
`work/server/net/minecraft/server/MinecraftServer.java` (scenario spacing 0.3 → 0.6).

---

## 2026-06-13 — Live dynamic split/merge gate: production SplitMergePolicy behind `-Dlattice.dynamicSplitMerge`

**Context:** The dynamic split/merge *mechanism* (`mergeRegion` + `SplitMergePolicy`
hook + policy-driven inbox migration) landed earlier today (commits `7783d76`, `81798e2`)
but was only **unit-gated** — no production policy was wired into `LatticeServer` and no
live `replayDiff` gate exercised a mid-replay topology change. HANDOFF "Next steps" #1.
"DeterminismHarness is the gate at every milestone" demanded a live oracle for the §1.6
topology-change path, not just unit tests. (Orchestrated: a `split-merge` agent on Sonnet;
lead re-verified all gates + reviewed the diff against §1.6 before committing.)

**Decision:** Add a `DYNAMIC_SPLIT_MERGE` flag that installs a deterministic production
`SplitMergePolicy`, and add the live gate. Oracle-first.

### What this IS

- **`LatticeServer.DYNAMIC_SPLIT_MERGE`** (`-Dlattice.dynamicSplitMerge`) — when set AND
  `numRegions >= 2`, installs a policy in the constructor: **merge** region 1 into region 0
  after tick 10, then **re-split** odd-id entities back into region 1 after tick 20. The
  policy is a pure function of `(dynamicPolicyTick, dynamicMergeFired, dynamicSplitFired,
  counts)` — all GlobalTickThread-only state — so decisions are thread-arrival-independent.
- **`rebuildEntityRegionIndex()`** — called from `tick()` after `coordinator.tick()` when a
  policy-driven topology change fired this tick (`indexRebuildNeeded`). Scans
  `stores[0..numRegions-1]` and rebuilds `entityRegionIndex` so `syncFromMC` routes entities
  to the correct store next tick. Identical to the rebuild in `repartitionByPosition`; safe
  after a merge (dissolved store empty — entities `kill()`ed during migration) and after a
  split (migrated entities absent from the surviving store). `regionFor(id) =
  entityRegionIndex.getOrDefault(id, id % numRegions)`, so the rebuild is load-bearing.
- **`build.gradle.kts`** — `lattice.dynamicSplitMerge` forwarded in `test`, `runServer`, and
  `replayDiff` parallelArgs.
- **4b.8 oracle** (`RegionCoordinatorTest` §15,
  `mergeResplit4b8_policyDrivenMergeThenResplit_hashFlat`) — unit-level mirror of the live
  gate: merge+resplit hash-flat vs a static 2-region baseline over 30 ticks (independent
  gravity+move, no cross-region messaging). Catches entity **data loss / double-count**
  (missing `kill()`), distinct from the 4b.7 oracle which catches **inbox loss**.

### What this IS NOT (honest scope)

- **`numRegions=2` only.** The production policy assumes exactly two pre-existing regions
  (merge 1→0, then re-split). Running with `regions=4 -Dlattice.dynamicSplitMerge=true` is a
  no-op (the `containsKey(0L)/(1L)` guards hold but the merge-then-resplit shape is
  meaningless with 4 regions). Known limitation, not a bug — a fuller policy is future work.
- **Still entityId-predicate split, not chunk-based.** The carved oracle keeps all entities
  in chunk 0 (single loaded chunk), so a chunk-based policy could not exercise the path; the
  live policy creates a synthetic second region via an `eid % 2` predicate. This is the §1.6
  result-invariance proof under a real mid-replay topology change, **not** the full Folia
  scheduling-safety geometry (growth limits, perimeter buffer, no-begin-adjacent).
- **Production server still defaults to a null policy.** The flag is opt-in; absent it,
  `tick()` step 7 is skipped and the 6 pre-existing gates are unaffected by construction.

### Invariants established

- **`rebuildEntityRegionIndex()` MUST run after any policy-driven topology change, before the
  next `syncFromMC`.** The `indexRebuildNeeded` flag in `tick()` is the mechanism; without it
  `syncFromMC` would route by stale `id % numRegions` and diverge.
- **Production path stays a null-policy no-op unless the flag is set** (carries forward the
  earlier ADR's invariant).
- **`DYNAMIC_SPLIT_MERGE` policy state is GlobalTickThread-only** — no synchronisation; the
  policy lambda runs serially in `coordinator.tick()` step 7 on the calling thread.

### Gate (lead re-verified, not agent-trusted)

| Command | Result |
|---|---|
| `./gradlew test` | 173 tests GREEN (172 + 4b.8) |
| `./gradlew replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2` | PASS 30/30 (new) |
| `./gradlew replayDiff` | PASS 30/30 (no-op confirmed) |
| `./gradlew replayDiff -Dlattice.regions=4 -Dlattice.schedCores=4` | PASS 30/30 (parallel no-op) |

**Discriminator:** removing `mergeRegion`'s `dissolved.store().kill(eid)` turns the new gate
**RED at tick 11** (one tick after the merge at tick 10) and GREEN when restored — the live
gate is sensitive to exactly the invariant it claims to protect. Committed `71b959f`.

### Files changed

| File | Change |
|---|---|
| `LatticeServer.java` | `DYNAMIC_SPLIT_MERGE` flag; policy install in constructor; `dynamicPolicyTick`/`*Fired`/`indexRebuildNeeded` fields; `tick()` rebuild hook; `rebuildEntityRegionIndex()` |
| `build.gradle.kts` | forward `lattice.dynamicSplitMerge` (test / runServer / replayDiff) |
| `RegionCoordinatorTest.java` | §15: 4b.8 merge+resplit oracle |

---

## 2026-06-13 — Dynamic split/merge: mergeRegion + SplitMergePolicy hook (oracle-first slice)

**Context:** Static spatial region assignment (`regionForChunk` + `repartitionBySpatialChunk`)
and a manual `splitRegion` already existed. The remaining "Next steps" item #1 was *dynamic*
split/merge: region topology changing at runtime as entity distribution shifts. Per §1.6 — the
single hardest invariant — a split or merge between tick N and N+1 must change scheduling but
produce bit-identical world state to never having changed topology. Per DECISIONS.md
(2026-06-02, mechanism-vs-policy), the split/merge *mechanism* is engine; the *trigger criterion*
is a mod-facing hook.

**Decision:** Add `mergeRegion`, a sealed `SplitMergeDecision` (Split | Merge), a
`SplitMergePolicy` functional hook, and end-of-tick policy invocation. Oracle-first (4b.0).

### What this IS

- **`mergeRegion(dissolvedId, survivingId)`** — migrates every entity from the dissolved
  region's store to the surviving store via the same `allComponentsOf`+`spawn` path
  `splitRegion` uses, kills each from the dissolved store, then deregisters the dissolved
  region. No new entity-migration mechanism; mirrors the established repartition path.

- **`SplitMergeDecision`** (sealed interface, `Split`/`Merge` records + `split`/`merge`
  factories) — the engine pattern-matches on it in `tick()` to dispatch to `splitRegion` /
  `mergeRegion`.

- **`SplitMergePolicy`** (`@FunctionalInterface`, `decide(Map<regionId,count>) -> List<decision>`)
  + **`setSplitMergePolicy`** — the mod-facing hook. Engine owns the mechanism; the policy owns
  the threshold/trigger. Keeping them separate is what lets the engine guarantee §1.6 regardless
  of the policy's criterion.

- **`tick()` step 7** — after message routing (step 6), if a policy is installed: build an
  unmodifiable `Map<regionId, entityCount>` snapshot, call the policy, execute returned decisions
  in policy-returned order on the calling thread (serial, deterministic). Decisions see the
  world state as of the end of the tick that just completed.

- **Oracles (3, written first, failed-first for the right reason):**
  - `merge4b5_receiverMergesIntoSender_hashFlatAcrossNeverMergedAndStaticOne` — §1.6 merge
    invariant: per-tick hash bit-identical across never-merged / merge-at-K=15 / static-one
    over 40 ticks, **with a cross-region message in flight** (`commit.message`) and a liveness
    assertion (`expectedE2Vy = -0.04*(ticks-1)`). Failed-first at tick 16 with a hash mismatch
    because the initial `mergeRegion` did not `kill()` migrated entities from the dissolved store
    (WorldStateHasher double-counted them); fixed by the in-loop kill.
  - `mergeRegion_migratesEntityDataAndDeregistersSource` — migration correctness + dissolved-store
    deregistration.
  - `dynamicTrigger4b6_splitPolicyFiresAndHashFlat` — policy-driven split is hash-flat vs a static
    two-region baseline.

### What this IS NOT (honest scope)

- **The policy-driven merge path does NOT migrate the dissolved region's pending inbox.**
  `mergeRegion`'s javadoc declares pending-inbox migration the caller's responsibility (mirroring
  `splitRegion`). In the §1.6 oracle the *test harness* does this manually
  (`r0.deliverMessages(r1.takePendingInbox())` before the merge), which is why merge4b5 is green.
  But in the **policy-driven path (step 7) the engine is the caller and does not do it** — so a
  merge triggered by the policy while *region-addressed* messages are staged for the dissolved
  region's inbox would lose them and violate §1.6. This path has **no oracle yet**. Entity-addressed
  messages are safe (they re-resolve next tick via `buildEntityToRegion()` to the entity's new
  region); only the region-addressed `pendingInbox` is at risk. **[CLOSED 2026-06-13, commit
  81798e2.]** Step 7's Merge dispatch now does `surviving.deliverMessages(dissolved.takePendingInbox())`
  before `mergeRegion` deregisters the dissolved region; `mergeRegion`'s direct-call contract is
  unchanged (the engine fulfils the caller's responsibility only on the policy path where it IS the
  caller). Oracle `policyMerge4b7_inboxMigratedOnPolicyDrivenMerge_hashFlat` (failed-first
  `f3255ed3…` vs `2c0cf42f…` at tick K+1) is now green. The `Split` dispatch needs no migration —
  `splitRegion` creates a fresh region with an empty inbox.

- **No production policy is wired into `LatticeServer`.** The hook exists; no threshold is installed
  on the live path. All replayDiff gates run with a null policy, so step 7 is a no-op there.

- **Not the full Folia split/merge invariant** (ticking-region growth limits, perimeter buffer,
  no-begin-ticking-adjacent, forced eventual merge of adjacent regions). This slice is the
  migrate-and-rehash mechanism + the §1.6 result-invariance proof, not the scheduling-safety
  geometry.

### Invariants established

- **`mergeRegion` MUST `kill()` migrated entities from the dissolved store.** Omitting it leaves
  them double-counted by `WorldStateHasher` → §1.6 divergence. The merge4b5 oracle catches this.
- **Production path stays a null-policy no-op.** `tick()` step 7 is skipped when no policy is
  installed; this is what keeps the 6 replayDiff gates unaffected by construction.
- **`ecs/` stays MC-free** — `RegionCoordinator` changes use only `Map`/`List`/`LinkedHashMap`/
  sealed interface/records/`LongPredicate`. No MC types.
- **Decisions execute in policy-returned order on the calling thread** — never reordered by thread
  arrival; the policy is responsible for self-consistent decisions (no two referencing the same
  region id).

### Files changed

| File | Change |
|---|---|
| `ecs/RegionCoordinator.java` | New: `mergeRegion`, `SplitMergeDecision` (sealed), `SplitMergePolicy`, `setSplitMergePolicy`, `buildEntityCountSnapshot`; `tick()` step 7 policy invocation |
| `ecs/RegionCoordinatorTest.java` | New sections 12–13: 3 oracle tests + 4b.5/4b.6 helpers |

**Gate:** 171 tests GREEN (168 + 3); all 6 replayDiff gates PASS 30/30 (agent-run), with
`replayDiff -Dlattice.spatialRegions=true -Dlattice.regions=4 -Dlattice.schedCores=4` PASS 30/30
independently re-verified by lead. Committed `7783d76`.

---

## 2026-06-12 — §2.1 region-owned chunk storage: applyBlockWrite + beginTick (step 2)

**Context:** After step 1 (per-region snapshot arrays, item-4 step 1), each `RegionBlockSnapshot`
was still a pure re-capture from the live MC `Level` every tick: `clear()` discarded the previous
tick's data, `capture()` re-read `LevelChunkSection.copy()` from the server. Block writes staged
via `Commit.setBlock` were applied to the MC `Level` by `applyBlockWrites` but never fed back into
the engine's own snapshot — so the engine's view of a block it just wrote was only consistent with
MC on the next tick's `capture()`, not because the engine owned the data. The goal of §2.1 is for
block writes staged through `Commit.setBlock` to apply to region-owned storage, and for the
engine's view of blocks to be served from storage it owns.

**Decision:** Introduce `applyBlockWrite` and `beginTick` on `RegionBlockSnapshot`; wire both
into `LatticeServer`; change `syncFromMC` to call `beginTick()` instead of `clear()`.

### What this IS

- **`RegionBlockSnapshot.applyBlockWrite(bx, by, bz, blockStateId)`** — writes a block-state
  into the engine's owned `sections` map using the same `SectionPos.blockToSectionCoord`
  arithmetic as `getBlockState`/`blockStateId`. If the target section does not yet exist in the
  owned map, a fresh all-air `PalettedContainer`-backed `LevelChunkSection` is created (using
  `Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)`). After this call the engine's
  snapshot is authoritative for that position — no MC round-trip needed to read it back.

- **`RegionBlockSnapshot.beginTick()`** — the per-tick-boundary method that replaces
  `clear()+capture()`. Clears only the `heightMap` (not yet engine-owned); the `sections` map
  is intentionally **not** cleared so that block writes applied in the previous tick survive into
  the next tick. Production code should call `beginTick()` rather than `clear()`.

- **`LatticeServer.applyBlockWrites` (updated)** — after writing to the MC `Level` (to keep the
  vanilla comparison baseline correct for `replayDiff`), now also calls
  `blockSnapshots[i].applyBlockWrite(...)` for every staged write. The engine's storage therefore
  tracks every block it writes without waiting for the next `capture()`.

- **`LatticeServer.syncFromMC` (updated)** — calls `blockSnapshots[i].beginTick()` instead of
  `blockSnapshots[i].clear()` before `capture()`. The owned section data survives the tick
  boundary; `capture()` is still called immediately after for height-maps and new-chunk seeding
  (see below).

- **Oracle test (`RegionBlockSnapshotOwnershipTest`, 5 cases)** — written first per 4b.0 method,
  failing to compile on HEAD for the right reason. Asserts: write is immediately readable; write
  survives `beginTick()`; unwritten positions stay AIR after `beginTick()`; MC-captured data also
  survives `beginTick()` without re-capture; section-key arithmetic is consistent at negative
  world-Y (`blockY = -61`).

### What this IS NOT (honest scope)

- **Not full MC-decoupling.** `capture()` is still called every tick. It re-reads height-maps
  (the engine does not yet own the heightmap path) and seeds sections for newly loaded chunks
  not yet in the owned storage. The `clear()+capture()` → `beginTick()+capture()` change is
  the smallest honest slice: owned section data persists, but the per-tick MC read is not yet
  eliminated.

- **Re-capture is idempotent for written sections** (not a correctness hazard). For sections
  already in the owned map, `capture()` overwrites with a fresh MC copy — but since
  `applyBlockWrites` already called `level.setBlock(...)` for every engine-written block, the
  MC `Level` contains the same data the engine owns. The re-read returns identical values.
  Eliminating the re-capture for already-owned sections (true full decoupling) requires owning
  the height-map path and is deferred.

- **`clear()` is kept for backward compatibility.** Existing unit tests that do a full-reset
  before seeding a custom section continue to work. New production code uses `beginTick()`.

- **No patch changes.** The `work/server/` patch set is unchanged. All MC-side wiring
  (`applyBlockWrites → level.setBlock`) was already in place from step 1.

### Invariants established

- **`applyBlockWrite` section-key arithmetic must match `getBlockState`:** both use
  `SectionPos.blockToSectionCoord(blockY)` and `SectionPos.asLong(cx, sy, cz)`. Any divergence
  would cause a write at position P to be invisible to the read at position P.
- **`beginTick()` must NOT clear `sections`** — clearing them would discard owned block writes
  and revert the engine to the re-capture-only model after one tick.
- **`applyBlockWrites` must write to BOTH MC Level and owned snapshot** (in that order) — MC
  first keeps the `replayDiff` comparison baseline correct; snapshot second keeps the engine
  authoritative. Swapping the order is harmless; omitting either half breaks either gate
  correctness or the ownership model.
- **`ecs/` boundary is clean:** `applyBlockWrite` and `beginTick` are on `RegionBlockSnapshot`
  (root package, MC-aware). `BlockSource` (in `ecs/`, MC-free) is unchanged. Unit tests that
  run without an MC bootstrap are unaffected.

### Files changed

| File | Change |
|---|---|
| `RegionBlockSnapshot.java` | New: `applyBlockWrite(bx,by,bz,stateId)` + `beginTick()`; updated class-level javadoc; added `PalettedContainer`/`Strategy` imports |
| `LatticeServer.java` | `applyBlockWrites`: also calls `snapshot.applyBlockWrite` per write; `syncFromMC`: calls `beginTick()` instead of `clear()` |
| `test/RegionBlockSnapshotOwnershipTest.java` | New: 5 oracle tests (written first, compiled-fail on HEAD) |

**Gate:** all 165 tests GREEN; all five `replayDiff` gates PASS 30/30 (plain; spatialRegions;
blockWriteCarved; regions=4/schedCores=4; spatialRegions+regions=4/schedCores=4).

---

## 2026-06-12 — §2.3 entity SoA authority flip: Position + Velocity seed-once under MOVEMENT_CARVED

**Context:** `LatticeServer.syncFromMC` is called once per tick before `coordinator.tick()`. In
the MOVEMENT_CARVED path it called `syncEntity(id, x, y, z, dx, dy, dz)` for every entity every
tick. `syncEntity` delegates to `ComponentStore.spawn(id, new Position(...), new Velocity(...))`,
which calls `setRaw` unconditionally — overwriting whatever `LiveMovementSystem` had committed on
the previous tick. The engine's own committed positions were silently discarded every tick, so
"ECS-computed position" was effectively a scratch computation reset each frame. ECS authority over
Position and Velocity was claimed in design but not enforced in code.

**Decision:** Add `seedPositionOnce(id, x, y, z)` and `seedVelocityOnce(id, dx, dy, dz)` — both
package-private, both guarded by `!stores[ri].has(id, ComponentClass.class)` before calling
`stores[ri].set(...)`. Replace the `syncEntity(...)` call in the MOVEMENT_CARVED second-pass of
`syncFromMC` with: `stores[regionFor(id)].spawn(id)` (entity registration, no-op if exists) + 
`seedPositionOnce` + `seedVelocityOnce`. The `syncEntity` method itself is left unconditional —
it is the raw spawn/routing path used by tests and the repartition path.

### What this IS

- **Authority flip for Position and Velocity.** After the first sync (first `syncFromMC` for a
  new entity), ECS owns both components. Subsequent `syncFromMC` calls for the same entity are
  no-ops for Position and Velocity. `LiveMovementSystem`'s committed values survive across ticks.

- **Same pattern as all other seedOnce methods** (`seedAgeOnce`, `seedPickupDelayOnce`,
  `seedFireTicksOnce`, `seedHealthOnce`). The design was already established; this slice applies
  it to the two movement components.

- **B3 fold-in (Level dissolution audit):** Added `int cachedMinY` field to `LatticeServer`,
  seeded from `level.getMinY()` on first entity seen in `syncFromMC`. Replaced
  `item.level().getMinY()` in `applyToMC` void-kill check with `cachedMinY`. One less live Level
  call per item per tick on the hot path. `MIN_Y` is a world constant for a given dimension; no
  drift risk.

- **`build.gradle.kts` test JVM property forwarding:** `tasks.test` now forwards all
  `lattice.*` system properties to the test JVM, so flag-conditional oracle tests are exercisable
  via `./gradlew test -Dlattice.movementCarved=true` without editing the build file.

- **Oracle tests (3 new, 168 total):** written first per 4b.0 method.
  - `soaAuthority_seedPositionOnce_isNoOpForExistingComponent` — primary discriminant
  - `soaAuthority_seedVelocityOnce_isNoOpForExistingComponent` — Velocity mirror
  - `soaAuthority_seedOnce_seedsFreshEntity` — positive case (first seed still writes)

### What this IS NOT (honest scope)

- **Not columnar SoA.** MC entity fields still exist and `applyToMC` still writes `setPos` /
  `setDeltaMovement` to them every tick. The entity object in the MC heap is not yet gone. This
  slice only prevents MC values from overriding what the engine computed — it does not eliminate
  the MC field as the storage medium.

- **Not a full §2.3 carve.** A real SoA carve would eliminate the MC entity fields from the MC
  server (via patch) and route all reads/writes through the ECS columns. That is deferred to the
  deep §2 cleanse (item 4 / item 5 of the roadmap).

### Invariants established

- **`seedPositionOnce`/`seedVelocityOnce` MUST use `has()` guard, never unconditional `set`.**
  Removing the guard silently reverts to the pre-flip model — the oracle tests catch this.
- **`syncEntity` stays unconditional.** It is the raw spawn/routing path used by repartition and
  tests. The guard lives only in the `syncFromMC` path. Putting it in `syncEntity` would break
  the repartition test (`syncEntity_routesToCorrectStoreAfterRepartition`), which expects a
  post-repartition call to update an existing entity's position.
- **`cachedMinY` seeded before `applyToMC` is called.** `syncFromMC` always runs before
  `applyToMC` in the server loop (`syncFromMC` → `tick()` → `applyToMC`). Seeding in
  `syncFromMC` ensures `cachedMinY != Integer.MIN_VALUE` by the time `applyToMC` needs it.

### Files changed

| File | Change |
|---|---|
| `LatticeServer.java` | New: `seedPositionOnce`, `seedVelocityOnce`, `cachedMinY` field; `syncFromMC` MOVEMENT_CARVED second-pass uses seed-once path; `applyToMC` uses `cachedMinY`; `syncEntity` javadoc clarified |
| `LatticeServerTest.java` | New: 3 oracle tests (`soaAuthority_*`) |
| `build.gradle.kts` | `tasks.test`: forward `lattice.*` properties to test JVM |

**Gate:** 168 tests GREEN; all six `replayDiff` gates PASS 30/30 (plain; movementCarved;
blockWriteCarved; spatialRegions; regions=4/schedCores=4;
spatialRegions+regions=4/schedCores=4).

---

## 2026-06-05 — §2.1 per-region block snapshot ownership

**Context:** `LatticeServer` held one shared `RegionBlockSnapshot` wired to all region schedulers.
Under multi-region use the shared instance captured ALL entities' chunks, not per-region subsets.

**Decision:** replace `blockSnapshot: RegionBlockSnapshot` with `blockSnapshots: RegionBlockSnapshot[N]`.
Each region gets its own instance wired at construction. `syncFromMC` partitions chunk-key collection
by `regionFor(entityId)` so each snapshot's chunk set covers only that region's entities' chunks.
Under `entityId%N` sharding two regions may still capture the same chunk independently — that is
correct (immutable section data, no races) and is a property of the sharding scheme, not a bug.
True disjoint chunk sets require spatial regions (4b.4(b), deferred).

**Gate:** replayDiff PASS 30/30 1-core and 4-regions/4-schedCores (ice-vs-grass discriminating world).

**Key invariant:** `blockSnapshots[i]` is wired to `schedulers[i]` once at construction; the same
instance is reused tick-to-tick (clear+capture cycles data in-place). `syncFromMC` uses the same
`regionFor(entityId)` routing as `syncEntity`, so an entity's chunk always ends up in its region's
snapshot.

---

## 2026-06-05 — §2.1 discriminating oracle: 3 vanilla-parity bugs fixed in LiveMovementSystem

**Context:** after the genuine Layer-2 cleanse (session 32), the `replayDiff` flat-world oracle still
PASSED — but the flat world (all grass, uniform friction=0.6) cannot distinguish correct from
incorrect `BlockSource` wiring. The ice-vs-grass scenario was built to make the oracle discriminating.
Three vanilla-parity bugs surfaced during that work.

**Bug 1 — vy signed zero (IEEE-754):**
`Block.updateEntityMovementAfterFallOn` zeros vy via `multiply(1,0,1)`. In vanilla, after gravity vy
is negative; `negative × 0 = -0.0` in IEEE 754. ECS used `0.0`, producing a different bit pattern
(equal under `==` but not under `Double.doubleToRawLongBits`). `VanillaStateHasher` hashes raw bits.
**Fix:** on landing use `-0.0` not `0.0` for vy: `vy = onGround ? -0.0 : vy * FRICTION_Y`.

**Bug 2 — chunk-boundary spawn placement:**
Spawn used `spawnChunk.getWorldPosition().getX() + 8.0`, placing items i=8,9 at x=16,17 (chunk 1).
Chunk 1 is not loaded in carved mode → entity count divergence at ticks 3–5.
**Fix:** offset changed to `+ 2.0`, placing all 10 items at x=2..11 (within chunk 0, x=0..15).

**Bug 3 — Entity.move() position-update threshold:**
`Entity.move()` (line ~735) skips `setPos` when `movSq ≤ 1e-7` AND `deltaSq - movSq ≥ 1e-7`. For
an on-ground entity with tiny vx (< 3.16e-4): floor clips vy to 0, leaving only vx² as movSq; vy
(after gravity) makes deltaSq >> movSq — both conditions met → vanilla skips setPos. ECS always
applied `x += vx`. First triggered at tick 18 when grass items' vx decayed to ~2e-4.
**Fix:** mirror the threshold in `LiveMovementSystem.run()`, using `actualDy = ny - pos.y()` (not vy)
in movSq so landing always updates position (ny - pos.y ≠ 0 when clipping to floor).

### Discriminator confirmed

Temporarily forcing `frictionBelow()` to return `0.6f` (grass for everything) makes replayDiff FAIL
at tick 26+ (ice items decelerate at grass rate). Reverted → PASS 30/30. The ice read is
load-bearing; the oracle is not vacuous.

### Invariants established

- `vy = onGround ? -0.0 : vy * FRICTION_Y` — signed zero must match IEEE-754 vanilla behavior.
- All spawn items must remain within chunk 0 (x=0..15) for the single-loaded-chunk oracle.
- `actualDy = ny - pos.y()` (not `vy`) in `movSq` — using `vy` would incorrectly skip position
  update on the air-to-ground transition edge.

### Files changed

| File | Change |
|---|---|
| `ecs/LiveMovementSystem.java` | vy = -0.0 on landing; `Entity.move()` threshold mirrored |
| `work/server/net/minecraft/server/MinecraftServer.java` | spawn offset +8.0 → +2.0 |
| `patches/server/*.patch` | Rebuilt to reflect spawn-position fix |

---

## 2026-06-05 — §2.1 genuine Layer-2 cleanse: BlockSource seam + view.blocks() direct reads

**Context:** the block-snapshot scaffold (session 31) captured `LevelChunkSection.copy()` into
`RegionBlockSnapshot`, but systems still received pre-flattened `FloorY`/`BlockFriction` scalar
components written by `syncFromMC`. The snapshot was not exposed through `View` — it was used only
in the serial sync step. The genuine cleanse makes the snapshot load-bearing for systems running
inside `coordinator.tick()`.

**Decision:** introduce `BlockSource` as a kernel-level interface in the `ecs` package (MC-free),
expose it via `View.blocks()`, and wire the frozen `RegionBlockSnapshot` through
`PhaseScheduler.setBlockSource()` so every view constructed during tick execution serves real block
data. Delete `FloorY` and `BlockFriction` components entirely.

### What this IS

- `BlockSource` is in `ecs/` — MC-free. `surfaceHeight(x,z)` + `frictionBelow(x,y,z)` + `NONE`
  constant. Pure-ECS tests continue to run without a MC bootstrap.
- `View.default BlockSource blocks()` returns `BlockSource.NONE` — existing code needs no changes.
- `PhaseScheduler.setBlockSource(BlockSource)` wires the frozen snapshot into every view at
  construction time. One call at construction; the same `RegionBlockSnapshot` instance is reused
  each tick (clear+capture cycles data in-place).
- `LiveMovementSystem` reads `view.blocks().surfaceHeight()` and `view.blocks().frictionBelow()`
  directly during `coordinator.tick()` — the snapshot is now load-bearing for a parallel system, not
  just for the serial sync step.

### What this IS NOT (honest scope)

- **Not region-owned.** `RegionBlockSnapshot` is still one server-level instance in `LatticeServer`.
  Region-owned snapshots (each covering only its spatial chunk footprint) are the next structural
  step.
- **Not discriminated by the flat-world oracle.** The `replayDiff` flat-world scenario (all grass,
  friction=0.6) passes but cannot distinguish correct from incorrect `BlockSource` wiring.
  Discrimination requires the ice-vs-grass unit test (session 33) or an ice-strip in the live world.

### Invariants established

- **`BlockSource` must remain MC-free** (in `ecs` package). Never put `BlockState` (MC type) in
  `View` or any `ecs/` interface; it breaks unit tests that run without MC bootstrap.
- **`PhaseScheduler.setBlockSource` is called once at construction** when `MOVEMENT_CARVED`. The
  same `RegionBlockSnapshot` is the `BlockSource` forever; `clear()+capture()` cycles data in-place.
- **`belowY = floor(pos.y - 0.500001)`** computed in `LiveMovementSystem.run()`, not in `syncFromMC`.
  This is the null-mainSupportingBlockPos path.
- **Discriminating unit test:** `liveMovementSystem_iceVsGrass_differentFrictionProducesDistinctVelocity`
  — two entities on grass vs ice after 1 tick; fails if `BlockSource` is not wired.

### Files changed

| File | Change |
|---|---|
| `ecs/BlockSource.java` | New: `surfaceHeight`, `frictionBelow`, `NONE` constant |
| `ecs/View.java` | Added `default BlockSource blocks()` returning `BlockSource.NONE` |
| `ecs/SnapshotView.java` | Added `BlockSource` field; constructor updated; overrides `blocks()` |
| `ecs/ChunkedView.java` | Added `BlockSource` field; constructor updated; overrides `blocks()` |
| `ecs/PhaseScheduler.java` | Added `currentBlockSource` + `setBlockSource(BlockSource)` |
| `RegionBlockSnapshot.java` | Implements `BlockSource`; added `surfaceHeight()` + `frictionBelow()` |
| `ecs/LiveMovementSystem.java` | Reads `view.blocks()` directly; ACCESS = Position+Velocity only |
| `LatticeServer.java` | Wires `blockSnapshot` as `BlockSource`; `syncFromMC` simplified |
| `test/LiveMovementSystemTest.java` | Uses `setBlockSource(flatWorld(...))`; `iceVsGrass` test |
| `ecs/FloorY.java` | **Deleted** — replaced by `view.blocks().surfaceHeight()` |
| `ecs/BlockFriction.java` | **Deleted** — replaced by `view.blocks().frictionBelow()` |

---

## 2026-06-04 — §2.1 block-snapshot scaffold: frozen LevelChunkSection.copy() replaces live Level reads

**Context:** `syncFromMC` previously called `level.getHeight()` and `level.getBlockState()` inline,
reading live MC state during the global-tick-thread sync step. These are the first block reads that
need to move into the ECS ownership model (§2.1 Layer 2 cleanse): eliminate the `Level` coupling
so that block data is accessed from a frozen snapshot, not from live server state.

**Decision:** introduce `RegionBlockSnapshot` — a server-level (one instance per `LatticeServer`)
object that captures `LevelChunkSection.copy()` (deep `PalettedContainer.copy()`) per non-air
section, plus WORLD_SURFACE heights per chunk column, on the global tick thread before
`coordinator.tick()`. `syncFromMC` reads from this frozen snapshot instead of calling live `Level`
APIs.

### What this IS

- Block-read source for `syncFromMC` relocated from live `Level` to a frozen snapshot.
- `LevelChunkSection.copy()` is the real `PalettedContainer` data: the actual Layer 2 block storage,
  now owned by the engine (no longer borrowed transiently from the server).
- Captured once per tick on the global tick thread; safe to read from any thread after capture
  (frozen data, no locks).

### What this IS NOT (honest scope)

- **Not region-owned.** One server-level instance in `LatticeServer`. Making it per-region (so each
  region snapshot covers only its spatial chunk footprint) is the next structural step.
- **Systems do not read it.** `LiveMovementSystem` still receives pre-flattened `FloorY`/
  `BlockFriction` scalar components. The snapshot is not exposed via `View`.
- **Not discriminated by the flat-world oracle.** The `replayDiff` flat-world scenario has uniform
  block friction (grass=0.6, stone=0.6, air-section→0.6). Per-position block state correctness is
  not tested by the current gate.

### Invariants established

- **`level.getHeight()` not `chunk.getHeight()`:** `Level.getHeight()` = `chunk.getHeight() + 1`.
  The snapshot capture loop calls `level.getHeight()` for semantic parity with the prior live reads.
  Locked in by existing replayDiff gate (height regression would break hash equality).
- **`ChunkPos.pack(x,z)` for chunk keys, `SectionPos.asLong(cx,sy,cz)` for section keys.**
  Do not mix these encodings.
- **Air sections skipped:** `getBlockState` returns `Blocks.AIR.defaultBlockState()` for all-air
  sections — identical to what live `Level.getBlockState` returns.
- **`belowY = Mth.floor(e.getY() - 0.500001F)`:** matches the null-mainSupportingBlockPos path of
  `ItemEntity.getBlockPosBelowThatAffectsMyMovement()`. Correct by reasoning; not discriminated by
  the flat-world oracle.

### Genuine next step (§2.1 continuation)

Expose the snapshot through `View` (`view.blockState(x, y, z)`) so that systems can read block state
during `coordinator.tick()`. Delete the `FloorY`/`BlockFriction` pre-flattening from `syncFromMC`.
Update `LiveMovementSystem` to call `view.blockState()` directly. This is the real §2.1 cleanse:
the snapshot becomes load-bearing for a system running in the parallel tick, not just for the serial
sync step.

### Files changed

| File | Change |
|---|---|
| `RegionBlockSnapshot.java` | New: frozen block snapshot — `LevelChunkSection.copy()` per non-air section + WORLD_SURFACE heights per chunk column |
| `LatticeServer.java` | Added `blockSnapshot` field; two-pass `syncFromMC` (collect+capture then sync); replaced live `Level` reads |

---

## 2026-06-03 — Phase 5 PoC: OffTickContext seam + PerlinNoise oracle + VectorNoiseKernel FMA shim

**Context:** Phase 5 design (§4) requires (a) an engine seam that mods use to submit work in
the §4 fenced determinism-tolerant zone, and (b) a first-party reference mod delivering the
scalar noise oracle, accelerated variants, and a capability probe.

**Decision:** Three-layer approach:

1. **Engine seam (`OffTickContext`, `ecs/`):** `Arena.ofShared()` + `Executors.newFixedThreadPool` in one `AutoCloseable`. The Arena provides off-heap `MemorySegment` allocation (FFM, final in JDK 22); the executor is the fenced pool where acceleration-legal work runs. Mod consumes only public API — same boundary discipline as `DemoMovementSystem`.

2. **Scalar oracle (`PerlinNoise`, `worldgen/`):** Standard Ken Perlin improved noise (2002). Fixed permutation table, pure float arithmetic (no transcendentals). Bit-deterministic by construction. `PerlinNoise.INSTANCE` is the singleton oracle that all accelerated paths are measured against.

3. **FMA shim (`VectorNoiseKernel`, `worldgen/`):** Vector API (JEP 529, incubating, `--add-modules jdk.incubator.vector`). Vectorizes the fade polynomial (`t^3*(t*(6t-15)+10)`) using `VectorOperators.FMA` over `FloatVector.SPECIES_PREFERRED` lanes. Permutation table lookups remain scalar (Java Vector API has no efficient gather over arbitrary int arrays). FMA vs. non-FMA introduces up to ~1 ulp divergence per step; the tolerance gate (§4.3) checks max abs diff < 1e-4 across 256 samples.

4. **Capability probe (`NoiseKernelProvider`, `worldgen/`):** Detects `jdk.incubator.vector.FloatVector` via `Class.forName` so that `VectorNoiseKernel` is never class-loaded when the module is absent. `best()` uses reflection to load `VectorNoiseKernel.INSTANCE` — avoids a hard static reference that would fail at startup without the module flag.

### Invariants established

- **Scalar oracle contract:** `PerlinNoise.fill()` == loop of `PerlinNoise.sample()` (bit-identical). Locked in by `scalarOracle_fill_matchesSampleLoop`.
- **Scalar oracle determinism:** same coords → same output, always. Locked in by `scalarOracle_bitIdenticalAcrossRepeatedCalls`.
- **FFM pipeline:** Arena-allocated `MemorySegment` round-trips correctly through an `OffTickContext.executor()` submitted task. Locked in by `offTickContext_arenaAllocatedSegment_storeAndRecoverNoiseSamples`.
- **Tolerance gate:** `VectorNoiseKernel.fill()` max abs diff vs scalar oracle < 1e-4. Locked in by `vectorKernel_fill_withinToleranceOfScalarOracle`. FMA is the deliberate source of sub-ulp divergence from scalar.

### Build constraints (do not break)

- `--add-modules jdk.incubator.vector` added to `tasks.withType<JavaCompile>` (compilation) and `tasks.test` (runtime). This is a soft dep: removing the module from the JVM still works — the capability probe returns `PerlinNoise.INSTANCE` and all 7 tests pass (the vector tests are skipped via `assumeTrue`).
- `--enable-native-access=ALL-UNNAMED` added to `tasks.test` to suppress FFM restricted-API warning from `Arena.ofShared()`.
- `VectorNoiseKernel` must NEVER be used on the deterministic tick path (§1.5 — FMA is not bit-identical to scalar). The `OffTickContext` fence is the enforcement boundary.

### Fallback branch verification

`NoiseKernelProvider.best()` delegates to `select(VECTOR_AVAILABLE)`. The `select(boolean)` overload is package-private so tests can exercise both branches without manipulating the JVM module graph:

- `noiseKernelProvider_select_false_alwaysReturnsScalar` — unconditional; proves the absent-module fallback always returns `PerlinNoise.INSTANCE`.
- `noiseKernelProvider_select_true_returnsVectorKernel` — conditional on `isVectorAvailable()`; proves the present-module path returns a different kernel instance.

Both branches are now tested. The capability-absent fallback is verified.

### Deliberately deferred

- GPU/CUDA native downcalls (needs C shim via `Linker.downcallHandle`).
- Live chunk-gen wiring into `MinecraftServer` (needs Phase 6 block state).
- Off-heap SoA buffers sharing ECS column layout (full §4.2 story; next Phase 5 session).
- `runWorldgenBenchmark` task showing worldgen throughput vs core count.

### Files changed

| File | Change |
|---|---|
| `ecs/OffTickContext.java` | New: engine seam — `Arena.ofShared()` + fenced executor |
| `worldgen/NoiseKernel.java` | New: kernel interface — `sample()` + default `fill()` |
| `worldgen/PerlinNoise.java` | New: scalar oracle — fixed PERM table, package-private `fade`/`lerp`/`grad` |
| `worldgen/VectorNoiseKernel.java` | New: FMA-accelerated shim — vectorizes fade polynomial; scalar gradient lookups |
| `worldgen/NoiseKernelProvider.java` | New + modified: capability probe — `select(boolean)` extracted for fallback testability |
| `test/.../WorldgenNoiseTest.java` | New: 7 tests (oracle determinism, fill==sample, FFM pipeline, probe, tolerance gate, select(false), select(true)) |
| `build.gradle.kts` | Added `--add-modules jdk.incubator.vector` (compile + test) + `--enable-native-access=ALL-UNNAMED` (test) |

---

## 2026-06-03 — GlobalTickThread: vanilla tick on calling thread, before coordinator

**Context:** with `coordCores > 1`, `RegionCoordinator.tick()` submits every region (including region 0) to a `FixedThreadPool`. Under the old model, the vanilla-tick OPAQUE system registered in region 0's scheduler at `Phase.MOVEMENT` ran on a pool thread — unsafe for global MC state (player join, world save, console).

**Decision:** move `vanillaTick.run()` to the caller's scope in `LatticeServer.tick(Runnable)`, before `coordinator.tick()`. Remove the OPAQUE "vanilla-tick" system from region 0's scheduler entirely.

```java
public void tick(Runnable vanillaTick) {
    vanillaTick.run();   // global step — always on the calling thread
    coordinator.tick();  // regional ECS — possibly parallel (axis A)
}
```

This is the Folia §2.2 GlobalTickThread pattern made concrete: global work (non-regionalizable) runs on the caller's thread; regional ECS work (parallelisable) runs on coordinator pool threads.

### Invariants established

- **Caller-thread guarantee:** `vanillaTick` always runs on the thread that called `tick()`, regardless of `coordCores`. Verified by `globalTick_runsOnCallerThread_underCoordParallelism` (thread-identity assertion; formerly failed when pool submitted region 0).
- **Before-all-ECS guarantee:** vanilla tick completes before any ECS system runs in any region. Verified by `globalTick_runsBeforeAllEcsSystems` (ordering assertion against `Phase.AI` system; formerly failed when OPAQUE system ran at `Phase.MOVEMENT` after `Phase.AI`).

### Design constraints (do not break these)

- The `tick(Runnable)` API signature is unchanged — patch 0005 wires `lattice.tick(vanillaTick)` into `MinecraftServer` and continues to work.
- The three prior seam tests (`tick_invokesVanillaTickRunnable`, `tick_persistentSchedulerComposesWithExtraSystem`, `tick_runnableSwappedEachTick`) encode vanilla-tick call semantics; they remain green.
- Do NOT reintroduce an OPAQUE system for the vanilla tick. That model was safe at `coordCores=1` (serial path runs on the calling thread) but becomes unsafe the moment a pool is introduced. The calling-thread guarantee is the correct abstraction.

### Files changed

| File | Change |
|---|---|
| `LatticeServer.java` | Removed `currentVanillaTick` field + OPAQUE "vanilla-tick" system registration. `tick()` calls `vanillaTick.run()` directly then `coordinator.tick()`. Updated class-level javadoc. |
| `LatticeServerTest.java` | Two new fail-first tests: `globalTick_runsOnCallerThread_underCoordParallelism` + `globalTick_runsBeforeAllEcsSystems`. Added `ArrayList` + `AtomicReference` imports. |

---

## 2026-06-02 — Entity-addressed messages: §3 contract extension for migration-safe inbox delivery

**Context:** the mixed inbox-consumer hazard (Ecosystem Cut Thread B). Two inbox consumers share a
region; one migrates, one stays. Region-addressed `commit.message(targetRegion, msg)` cannot be
correctly split at migration time: the crossing-tick message is already in the pre-migration region's
inbox when repartition runs, so the migrating entity's receiver misses it.

**Decision:** extend the §3 API with `commit.messageToEntity(long targetEntityId, Object payload)`.
The coordinator defers resolution to the **start of the next tick, after repartition**, not at
end-of-tick routing time. This is load-bearing: resolving at routing time (before repartition) still
strands the crossing-tick message and does not fix the hazard.

### Invariants preserved (§1.6 is NOT weakened)

- **One-tick latency:** identical to region-addressed messages — staged during tick N, delivered at
  the start of tick N+1.
- **Deterministic order:** entity messages are drained in sorted-source-region-id order (same
  discipline as region-addressed drain); grouped by target region in that order for delivery.
- **Split-invariance:** delivery follows the entity's post-repartition region, which is exactly the
  §1.6 requirement: region boundaries must not change outcomes.

### Design constraints (do not break these)

- **Delivery is to the entity's region inbox, not a private mailbox.** Co-resident entities see each
  other's entity-addressed messages; receivers must filter by payload type or a `targetId` field
  (the established pattern: `EntityMsg(targetId, payload)`, mirroring `KtLightingSystem`'s
  `LightPayload`).
- **`pendingEntityMessages` in `RegionCoordinator` must not be collapsed into end-of-tick routing.**
  The deferral (collect at end-of-tick, deliver at start-of-next-tick) is the fix. A future
  "simplification" that delivers at routing time restores the hazard.

### Files changed

| File | Change |
|---|---|
| `Commit.java` | New `messageToEntity(long, Object)` method |
| `CommitBuffer.java` | `EntityMessageOp` record + `messageToEntity` impl + `entityMessages()` drain |
| `PhaseScheduler.java` | `pendingEntityMessages` list; collected in `applyCommits`; drained via `drainEntityMessages()` |
| `Region.java` | `drainEntityMessages()` delegation |
| `RegionCoordinator.java` | `pendingEntityMessages` field (with load-bearing comment); `buildEntityToRegion()`; restructured `tick()` to deliver entity messages at start, collect at end |
| `LatticeServerTest.java` | `EntityMsg` tagged-payload record; rewritten `registerMixedConsumerSystems`; `spatialThreadB_mixedInboxConsumers_entityAddressedMessages_hashFlatAcrossAllConfigs` (was `@Disabled`) now green |

---

## 2026-06-02 — Engine boundary: mechanism-vs-policy, not API-vs-implementation (3-layer model)

**Refines and supersedes the imprecise "loader = API only" framing.** The earlier directive
(recorded in the `mod-vs-engine-boundary` memory) said "chunk management → mod." That conflated
two different things under one word and is corrected here. The dividing line between engine and
mod is **mechanism vs. policy**, not API vs. implementation.

- **Mechanism → engine.** The machinery that makes data races *unrepresentable* is a property of
  the shared substrate; a mod physically cannot own a thread-safety contract. Design §2's whole
  method is "remove shared mutable state *from the host*" — only the engine can do that. So the
  §2 cleanses are unavoidably engine work, even though they are not "pure API."
- **Policy → mod.** Specific game behavior running *on top of* the contract, verifiable by
  replay-diff (each annotation a pure optimisation per §3.3).

### Three layers

1. **Kernel (pure mechanism):** ECS (`Component`/`ComponentStore`), `PhaseScheduler`, `Commit`/
   `CommitBuffer`, `Region`/`RegionCoordinator`, `LatticeRng`, `WorldStateHasher`,
   `DeterminismHarness`. No game knowledge.
2. **Cleansed host (the host made thread-safe — §2):** de-godded `Level` → per-region world-views,
   region-owned chunk storage (`PalettedContainer`), entity SoA columns, the stateless-lighting
   *substrate* (phase + cross-region deferral path), region-owned scheduled-tick queues,
   `GlobalTickThread`, immutable registries, the cross-region message bus, the FFM off-tick hook.
   This is **engine** — host-specific, not pure mechanism, but still the engine.
3. **Reference mods (policy):** gravity/movement/collision/AI, lighting *propagation logic*,
   redstone behavior, the worldgen noise kernel + GPU shim.

### The one genuine reclassification

- **Chunk *ownership* / region assignment / split-merge *mechanism* / tick coordination = engine**
  (axis-A infrastructure = `RegionCoordinator`). This is consistent with "region infrastructure =
  engine" already in the boundary memory.
- **Chunk *content* / worldgen / GPU processing = mod** (already settled: ROADMAP §6/§9, Phase 5
  ships as a reference mod).
- The split-merge **trigger policy** (density thresholds, *when* to split) is a **mod-facing hook**
  — same pattern as the §2.5 redstone partition hook. Mechanism in engine, policy hookable.

Already de-facto true before this entry: the SoA storage substrate (§2.3) is engine; only entity
*behavior* (`MovementSystem`) migrates to a mod. GPU-as-mod was already recorded. **No determinism
contract weakens; nothing in the design doc is contradicted.** Confirmed with user 2026-06-02.

---

## 2026-06-02 — Milestone K actual toolchain: Kotlin 2.2.0, jvmTarget=JVM_24

**Supersedes the pin in the 2026-06-02 Kotlin decision below.** That entry specified Kotlin
2.4.0 stable + `jvmTarget = 26`. The actual shipped version is different:

- **Kotlin version: 2.2.0** — Kotlin 2.4.0 is not yet available on Maven Central as of
  the session that shipped Milestone K (2026-06-02). The DECISIONS.md planned for a future
  release; the build uses the latest stable version found on Maven Central at the time.
- **jvmTarget: JVM_24** — Kotlin 2.2.0 does not support jvmTarget=26; it logs a fallback
  warning and uses JVM_24. Engine Java bytecode stays at 26 (unchanged, as required).
- **gradle.properties addition:** `kotlin.jvm.target.validation.mode=warning` — downgrade
  the Gradle consistency check from error to warning. The check fires because `compileJava`
  (26) and `compileKotlin` (24) are at different targets. Benign on JDK 26.

**Revert recipe when Kotlin 2.4.0 ships:**
1. Update `kotlin("jvm") version "..."` in `build.gradle.kts`
2. Change `jvmTarget.set(JvmTarget.JVM_24)` to `jvmTarget.set(JvmTarget.JVM_26)`
3. Remove `kotlin.jvm.target.validation.mode=warning` from `gradle.properties`
4. Rerun all tests — must stay green

**Known Kotlin interop constraints discovered during K (not in the original Kotlin decision):**
- `@JvmField` on companion `ACCESS` is mandatory for the scheduler's reflection path
- Two `query()` overloads (1-type, 2-type) require `@JvmName` to avoid JVM signature clash
- `Double * Float` is a type error in Kotlin; use `0.98f.toDouble()` as a non-const `val`

---

## 2026-06-02 — Kotlin as the primary mod-development language

Kotlin becomes the **primary mod-authoring language**; Java stays fully supported. This is a
front-end decision, not a contract change (see `ROADMAP.md` §1).

### Engine stays Java; only the §3 mod-facing API goes Kotlin-first

The deterministic engine (`PhaseScheduler`, `ComponentStore`, `Commit`/`CommitBuffer`,
`RegionCoordinator`/`Region`, `LatticeRng`, `WorldStateHasher`) **remains Java** — it is the hot
tick path, already audited for `strictfp` + `StrictMath` (§1.5), and green. A Kotlin front-end
wraps the *same* §3 types (`Component`, `LatticeSystem`, `Access`, `View`, `Commit`, `Phase`),
compiling down to exactly the types the scheduler already reads. Consistent with "design doc wins":
adding a front-end, not contradicting §3.

### Bytecode target: NO change needed (supersedes the original `--release 25` plan)

**Kotlin 2.4.0-RC2 (2026) added `jvmTarget 26` support** — the compiler can now generate Java 26
bytecode. The initial plan (drop to `--release 25`) is therefore unnecessary. The engine's existing
bytecode target is unchanged. When Milestone K is activated, pin Kotlin 2.4.0 stable (or the latest
≥ 2.4.0) and set `jvmTarget = 26` directly.

### Kotlin version: Kotlin 2.4.0 stable (or latest ≥ 2.4.0), `jvmTarget = 26`

Kotlin 2.x via the `kotlin("jvm")` Gradle plugin. `kotlin-stdlib` ships with the loader. Exact patch
version pinned during K1 after confirming clean interop with the bytecode-25 engine classfiles.

### Kotlin determinism rules (enforced by wrappers + doc, see ROADMAP §7)

`kotlin.math.{sin,cos,…}` delegates to `java.lang.Math`, not `StrictMath` — forbidden on the tick
path; `lattice.math.*` StrictMath wrappers are the safe path. Coroutines forbidden on the
deterministic tick path (scheduling nondeterminism, same reasoning as SIMD/GPU §1.5).

---

## 2026-05-31 — Phase 0 initial toolchain

### Minecraft version: 26.1

Mojang switched to CalVer in 2026. `26.1` (released March 2026, latest patch `26.1.2`) is the
current stable release. Chosen because VanillaGradle 0.3.x specifically targets it and because it
is the newest stable release with solid toolchain support. MC 26.1 requires **Java 25** to run.

### JDK: 26 (system — no additional JDK needed)

JDK 26.0.1 is already on PATH. MC 26.1 requires Java 25+, so JDK 26 satisfies everything:
- Running the Gradle daemon (Gradle 9 requires JVM 17+)
- Compiling/running the decompiled server (MC 26.1 requires Java 25+)
- VanillaGradle 0.3.x (requires Java 25)
- Future Lattice engine code (design requires JDK ≥22 for FFM — JDK 26 is fine)

No JDK 21 needed. Do not change `JAVA_HOME` or `archlinux-java` settings.

### Decompile/remap toolchain: VanillaGradle 0.3.2 (SpongePowered)

VanillaGradle 0.3.x handles the full pipeline: download the official Mojang-unobfuscated MC jar,
decompile via Vineflower. Note: **0.3.0 removed de-obfuscation** — MC 26.1 ships with official
readable symbols from Mojang, so no manual remap step is needed.

VanillaGradle 0.2.x was considered but rejected: it has dependency resolution errors on MC 1.21+
(per upstream issue #149), and MC is now on CalVer (26.x) anyway which 0.2.x does not support.

### Gradle: 9.2.1

Required by VanillaGradle 0.3.x. Gradle 9.2.1 requires JVM 17+ for its daemon (JDK 26 satisfies
this). Using Gradle wrapper pinned to 9.2.1 — no system Gradle installation required after
bootstrapping.

### Kotlin DSL for build scripts

`build.gradle.kts` / `settings.gradle.kts`. Better IDE support and type-safety over Groovy DSL.
No reason to use Groovy for a greenfield project.

### GitHub: MainulF account, public repo `lattice`

Repository lives under the `MainulF` GitHub account (Mainul Fahad, mfahad70@stuy.edu).
Visibility: public. Patches-not-source model makes a public repo legally safe (per PLAN §2).
Confirmed with user 2026-05-31.
