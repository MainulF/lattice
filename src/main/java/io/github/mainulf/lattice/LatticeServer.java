package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.*;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Integration point between the Lattice ECS engine and the vanilla MC server.
 *
 * <h2>Multi-region architecture (Milestone S)</h2>
 * {@code LatticeServer(numRegions)} creates {@code numRegions} independent regions, each
 * with its own {@link ComponentStore} and {@link PhaseScheduler}, coordinated by a single
 * {@link RegionCoordinator}. Entities are assigned to regions by
 * {@code entityId % numRegions} — a deterministic pure function of the stable MC network ID.
 *
 * <p>The default no-arg constructor creates a single region, preserving the Phase-1/2/3
 * behaviour exactly.
 *
 * <h2>GlobalTickThread seam</h2>
 * {@link #tick(Runnable)} runs the {@code vanillaTick} runnable first, on the <em>calling
 * thread</em>, before delegating to the coordinator. Global MC state (player join, world save,
 * console commands) is therefore never touched from a coordinator pool thread, satisfying the
 * Folia §2.2 GlobalTickThread contract even when {@code coordCores > 1}.
 *
 * <h2>Carved movement (Phase 1+)</h2>
 * When {@link #MOVEMENT_CARVED} is set (via {@code -Dlattice.movementCarved}), a
 * {@link MovementSystem} is registered on every region's scheduler. Call
 * {@link #syncFromMC(Iterable)} before {@link #tick(Runnable)} and
 * {@link #applyToMC(Iterable)} after; each routes to the owning region via entity ID.
 */
public final class LatticeServer implements AutoCloseable {

    /** Set via {@code -Dlattice.movementCarved} to enable the MovementSystem carve. */
    public static final boolean MOVEMENT_CARVED =
        System.getProperty("lattice.movementCarved") != null;

    /** Set via {@code -Dlattice.ageCarved} to enable the LifetimeSystem carve. */
    public static final boolean AGE_CARVED =
        System.getProperty("lattice.ageCarved") != null;

    /** Set via {@code -Dlattice.pickupCarved} to enable the PickupDelaySystem carve. */
    public static final boolean PICKUP_CARVED =
        System.getProperty("lattice.pickupCarved") != null;

    /** Set via {@code -Dlattice.fireCarved} to enable the FireSystem carve. */
    public static final boolean FIRE_CARVED =
        System.getProperty("lattice.fireCarved") != null;

    /** Set via {@code -Dlattice.healthCarved} to enable the HealthSystem carve. */
    public static final boolean HEALTH_CARVED =
        System.getProperty("lattice.healthCarved") != null;

    /**
     * Set via {@code -Dlattice.spatialRegions} to auto-drive {@link #repartitionBySpatialChunk}
     * each tick. When true, the server loop calls {@code repartitionBySpatialChunk()} after
     * {@code applyToMC} and before the next {@code syncFromMC}, keeping every entity in the
     * region that owns its current chunk. Requires at least one carved system so entities
     * exist in the ECS stores.
     */
    public static final boolean SPATIAL_REGIONS =
        System.getProperty("lattice.spatialRegions") != null;

    /**
     * Set via {@code -Dlattice.blockWriteCarved} to explicitly exercise the {@link BlockCopySystem}
     * feature under test (§2.1 block-write replayDiff gate — Option B): the full
     * {@code Commit.setBlock} → {@code applyBlockWrites} → {@code Level.setBlock} round-trip
     * against vanilla, with the copied state ID read from the frozen block snapshot.
     *
     * <p>{@link BlockCopySystem} itself is registered whenever {@link #RUNS_ECS_PIPELINE} is
     * true, not only when this flag is set — see that field's javadoc for why: in every other
     * gate this same system also stands in for the oracle scenario's tick-5 ICE fixture, so the
     * MC-patch raw fallback doesn't have to run in a process that already has a live
     * {@code Commit} pipeline.
     *
     * <p>The source/target positions are hard-coded to the oracle scenario layout: source at
     * (0, -61, 8) (the marker ICE block placed by the scenario patch) and target at (8, -61, 8)
     * (item-6's standing position — GRASS → ICE). After tick 5 item 6 slides at ice
     * friction in both runs so the hash matches vanilla.
     */
    public static final boolean BLOCK_WRITE_CARVED =
        System.getProperty("lattice.blockWriteCarved") != null;

    /**
     * True when this process runs the ECS/{@code Commit} pipeline at all — i.e.
     * {@code syncFromMC}/{@code applyToMC} actually execute in {@code MinecraftServer.tick()}.
     * Any of {@link #MOVEMENT_CARVED}, {@link #AGE_CARVED}, {@link #PICKUP_CARVED},
     * {@link #HEALTH_CARVED}, {@link #BLOCK_WRITE_CARVED} being set makes this true.
     *
     * <p>Extracted so MC-patch code (which cannot see the individual flags without hand-copying
     * the OR chain) and {@link BlockCopySystem} registration share one invariant: the oracle
     * scenario's tick-5 ICE fixture uses the raw {@code level.setBlock} fallback <em>iff this is
     * false</em> (a genuinely-vanilla process with no {@code Commit} pipeline to route through);
     * otherwise it goes through {@link BlockCopySystem}/{@code Commit}, which keeps the write
     * visible to {@link RegionBlockSnapshot}'s owned storage without a re-sync from {@code Level}.
     *
     * <p>{@link #FIRE_CARVED} and {@link #MERGE_CARVED} are deliberately excluded: in every gate
     * in the current matrix neither is ever set without at least one of the flags above also
     * being set, so they add nothing here. If that ever changes, revisit.
     */
    public static final boolean RUNS_ECS_PIPELINE =
        MOVEMENT_CARVED || AGE_CARVED || PICKUP_CARVED || HEALTH_CARVED || BLOCK_WRITE_CARVED;

    /**
     * {@code -Dlattice.liveScenario}: the live-path gate. With {@code -Dlattice.tickLimit} the
     * server hashes and halts as in the oracle, but ticks through the normal path (vanilla's own
     * entity loop over force-loaded chunks) instead of the oracle's explicit loop.
     */
    public static final boolean LIVE_SCENARIO = System.getProperty("lattice.liveScenario") != null
        || System.getProperty("lattice.benchScenario") != null;
    /** M5 live benchmark fixture (implies {@link #LIVE_SCENARIO}). */
    public static final boolean BENCH_SCENARIO = System.getProperty("lattice.benchScenario") != null;

    /**
     * The process is the replay oracle: {@code MinecraftServer} drives sync, an explicit entity
     * loop, the regional step and apply itself. Otherwise the regional step runs from the live
     * hooks ({@link #liveBeforeEntities}, {@link #liveAfterEntities}) inside the overworld tick.
     */
    public static final boolean ORACLE_HOST = System.getProperty("lattice.tickLimit") != null && !LIVE_SCENARIO;

    /**
     * Whether Lattice owns this entity's carved behaviour: an overworld, non-passenger
     * {@link ItemEntity}. Every carve guard in the MC patch tests this, so items in other
     * dimensions, riders, mobs and players stay entirely vanilla.
     */
    public static boolean owns(Entity e) {
        return e instanceof ItemEntity && !e.isPassenger() && e.level().dimension() == Level.OVERWORLD;
    }

    /**
     * Set via {@code -Dlattice.mergeCarved} to suppress vanilla
     * {@code ItemEntity.mergeWithNeighbours()} and enable the ECS {@link MergeSystem} carve
     * (B1). When set, item-stack merging is resolved once per tick by {@link MergeSystem},
     * wired as a {@link RegionCoordinator.MergeResolver} — a global, non-region-scoped hook
     * consulted after every region has ticked — rather than a per-region system, because a
     * same-tick cross-region interaction cannot be expressed through the one-tick-latency
     * message bus without breaking either vanilla parity or §1.6 (see {@link MergeSystem}'s
     * javadoc for the full argument).
     */
    public static final boolean MERGE_CARVED =
        System.getProperty("lattice.mergeCarved") != null;

    /**
     * Set via {@code -Dlattice.fallingBlockCarved} to enable the §2.5 sub-track D carve:
     * Lattice owns the {@code FallingBlock} scheduled tick outright, rather than relocating a
     * side effect out of vanilla's still-authoritative {@code LevelTicks}. The
     * {@code FallingBlock.java} patch suppresses vanilla's own {@code scheduleTick} registration
     * under this flag, so vanilla's {@code LevelTicks} never learns about the position and never
     * calls {@code FallingBlock.tick()} — {@link FallingBlockFxSystem} (registered per region,
     * {@link Phase#BLOCK_FX}) is the sole driver of fire-timing and eligibility, reading the
     * frozen per-region {@link RegionBlockSnapshot} rather than a live {@code Level}.
     *
     * @see #stageFallingBlockSchedule(int, int, int, int, int)
     * @see #applyFallingBlockFalls(Level)
     */
    public static final boolean FALLING_BLOCK_CARVED =
        System.getProperty("lattice.fallingBlockCarved") != null;

    /**
     * Set via {@code -Dlattice.fluidCarved} to enable the §2.5 sub-track D fluid carve: Lattice
     * owns water's scheduled ticks outright. The {@code ServerLevel.fluidTicks} patch routes
     * every WATER/FLOWING_WATER {@code schedule} call into {@link #stageFluidSchedule} instead of
     * vanilla's {@code LevelTicks}, so vanilla never fires a water tick; {@link FluidTickResolver}
     * decides when each is due and what it does, from engine-owned block storage.
     *
     * @see #resolveFluidTicks
     */
    public static final boolean FLUID_CARVED =
        System.getProperty("lattice.fluidCarved") != null;

    /**
     * {@code -Dlattice.fluidStrict}: throw if any due water tick is handed back to vanilla —
     * an unmodelled/uncaptured component, or a read-set mismatch at commit. Gate mode: proves
     * the oracle's water ran through {@link FluidTickResolver}, not through the fallback.
     */
    public static final boolean FLUID_STRICT =
        System.getProperty("lattice.fluidStrict") != null;

    /**
     * {@code -Dlattice.fluidForceFallback}: resolve nothing — hand every due water tick to
     * vanilla's {@code tickFluid}, in Lattice's drain order. Isolates the host plumbing (queue,
     * dedup, drain order, chunk predicate) from the water model.
     */
    /**
     * {@code -Dlattice.blockTicksCarved}: every block scheduled tick (redstone, observers, lamps,
     * fire, ...) is staged into Lattice's region-owned queues instead of vanilla's
     * {@code LevelTicks}, and drained by {@link #runBlockTicks} in vanilla's exact order at
     * vanilla's drain point. The engine owns the queue (mechanism); what a tick <em>does</em>
     * is still vanilla's own {@code Block.tick} (policy — a mod may replace it).
     */
    public static final boolean BLOCK_TICKS_CARVED =
        System.getProperty("lattice.blockTicksCarved") != null;

    /**
     * {@code -Dlattice.blockTicksDrop}: negative control for the block-tick oracle — drain the
     * Lattice queue but never run it. The scenario gate must FAIL under this flag.
     */
    /**
     * {@code -Dlattice.blockEventsCarved}: {@code ServerLevel.blockEvent} (pistons, note blocks,
     * chests, bells, ...) goes to Lattice's region-owned FIFOs instead of vanilla's level-global
     * {@code blockEvents} set; {@code runBlockEvents} polls them back in global insertion order.
     */
    public static final boolean BLOCK_EVENTS_CARVED =
        System.getProperty("lattice.blockEventsCarved") != null;

    static final boolean BLOCK_EVENTS_DROP = System.getProperty("lattice.blockEventsDrop") != null;

    static final boolean BLOCK_TICKS_DROP = System.getProperty("lattice.blockTicksDrop") != null;

    public static final boolean FLUID_FORCE_FALLBACK =
        System.getProperty("lattice.fluidForceFallback") != null;

    /**
     * Set via {@code -Dlattice.dynamicSplitMerge} to install a {@link RegionCoordinator.SplitMergePolicy}
     * that triggers off <em>observed region entity-count thresholds</em>, not a scripted tick
     * number. Requires {@code numRegions >= 2}.
     *
     * <p>Sequence, starting from the initial 2-region state (entities split {@code id%2}):
     * once region 1's observed count drops to {@link #MERGE_LOW_THRESHOLD} or below (driven by
     * real despawns in the oracle scenario — TNT/bomb at tick 2, near-death items at tick 25 —
     * not a scripted tick), region 1 merges into region 0. Once the consolidated region 0's count
     * then rises to {@link #SPLIT_HIGH_THRESHOLD} or above (true immediately post-merge, since
     * merging concentrates both regions' entities into one), region 0 splits again, moving
     * odd-id entities back into region 1.
     *
     * <p>Partition: with {@link #SPATIAL_REGIONS} a split and a merge are ops on
     * {@link ChunkOwnership} — they move chunks (and every chunk-keyed queue and snapshot with
     * them), and entities follow their chunk; the split pivot is the median occupied chunk. Without
     * it, regions are identity shards and the split moves odd-id entities (DECISIONS 63c).
     *
     * <p>This is the live-oracle gate for §1.6 dynamic topology: the per-tick
     * {@link VanillaStateHasher} hash must be bit-identical to the vanilla run across the
     * entire 30-tick window, including the two count-triggered topology transitions. Each firing
     * decision is logged with the observed count that triggered it (causality visible in
     * replayDiff's carved.log, not just an assumed pass).
     *
     * <p>Production path is unchanged when this flag is absent — {@link RegionCoordinator}
     * step 7 remains a no-op (null policy).
     */
    public static final boolean DYNAMIC_SPLIT_MERGE =
        System.getProperty("lattice.dynamicSplitMerge") != null;

    /** Region 1 merges into region 0 once region 1's observed count is &lt;= this. */
    private static final long MERGE_LOW_THRESHOLD = 4;

    /** Region 0 splits (odd ids move to region 1) once its post-merge observed count is &gt;= this. */
    private static final long SPLIT_HIGH_THRESHOLD = 8;

    /**
     * Pure decision logic for {@link #DYNAMIC_SPLIT_MERGE}'s merge trigger, extracted from the
     * policy lambda so it is unit-testable against a fabricated count map without needing a
     * live {@link LatticeServer} or MC bootstrap (the flag itself is a {@code static final}
     * baked in at class load, so the installed policy can't be exercised standalone per-test).
     *
     * @param counts        region-id → entity-count snapshot, as passed to
     *                      {@link RegionCoordinator.SplitMergePolicy#decide}
     * @param alreadyMerged whether the merge decision has already fired once
     */
    static boolean densityMergeShouldFire(Map<Long, Long> counts, boolean alreadyMerged) {
        Long region1Count = counts.get(1L);
        return !alreadyMerged && region1Count != null
            && region1Count <= MERGE_LOW_THRESHOLD && counts.containsKey(0L);
    }

    /**
     * Pure decision logic for {@link #DYNAMIC_SPLIT_MERGE}'s re-split trigger. See
     * {@link #densityMergeShouldFire} for why this is extracted as a standalone static method.
     *
     * @param counts         region-id → entity-count snapshot
     * @param merged         whether the merge decision has already fired
     * @param alreadySplit   whether the split decision has already fired once
     */
    static boolean densitySplitShouldFire(Map<Long, Long> counts, boolean merged, boolean alreadySplit) {
        Long region0Count = counts.get(0L);
        return merged && !alreadySplit && !counts.containsKey(1L)
            && region0Count != null && region0Count >= SPLIT_HIGH_THRESHOLD;
    }

    /**
     * Singleton reference, set at construction and cleared at {@link #close()}.
     * Used by {@link #stageBombDamage} which is called from the vanilla explosion patch
     * on the GlobalTickThread (inside {@code vanillaTick.run()}, before
     * {@code coordinator.tick()} fans out). Never call {@code stageBombDamage} from a
     * region or scheduler pool thread — there is no synchronisation.
     */
    private static volatile LatticeServer INSTANCE;

    private final int numRegions;
    // §1.6 the one authority over chunk → region; split/merge (spatial mode) appends ops to it.
    private final ChunkOwnership ownership;
    private final ComponentStore[] stores;
    private final PhaseScheduler[] schedulers;
    private final Region[] regions;
    private final RegionCoordinator coordinator;

    // Routing cache: entity ID → region index. Rebuilt by repartitionByPosition after
    // the coordinator migrates entities. repartitionByPosition is the sole mutation path
    // for existing entities; new entities fall through to defaultRegionFor (entityId%N).
    // This is intentionally separate from RegionCoordinator.buildEntityToRegion(), which
    // is rebuilt every tick for entity-addressed message routing — this map serves
    // between-tick sync (syncFromMC / applyToMC) and is only valid after a repartition.
    private final HashMap<Long, Integer> entityRegionIndex = new HashMap<>();

    // §2.3 B3: cache Level.getMinY() so applyToMC does not call it via item.level() every tick.
    // Seeded on first sync (first entity seen in syncFromMC). MIN_Y is a world constant for a
    // given dimension; no drift concern. Initialised to Integer.MIN_VALUE as sentinel.
    private int cachedMinY = Integer.MIN_VALUE;

    /** §3 mods loaded from {@code -Dlattice.modsDir}; {@link io.github.mainulf.lattice.mod.LoadedMods#EMPTY} if unset. */
    private final io.github.mainulf.lattice.mod.LoadedMods mods;

    // Dynamic split/merge policy state (used only when DYNAMIC_SPLIT_MERGE is set).
    // All fields are only written/read on the GlobalTickThread (the thread that calls tick()),
    // so no synchronisation is needed.
    private boolean dynamicSplitFired  = false;
    private boolean dynamicMergeFired  = false;
    private boolean gameRulesLogged = false;
    private int     dynamicPolicyTick  = 0;   // incremented in tick() before coordinator.tick()
    // Flag set when the coordinator's region topology changed this tick; triggers an
    // entityRegionIndex rebuild at the end of tick() so syncFromMC routes correctly next tick.
    private boolean indexRebuildNeeded = false;

    // §2.1 block snapshots: one per region, each capturing only that region's entities' chunks.
    // Per-region ownership means each snapshot's chunk set is exactly the set of chunks
    // occupied by that region's entities — no spurious inter-region chunk reads.
    // Under entityId%N sharding two regions may still share chunks (same chunk, different
    // entities); that is correct: each snapshot independently reads the same shared block data.
    private final RegionBlockSnapshot[] blockSnapshots;

    // §2.5 sub-track D: per-region falling-block scheduled-tick queues. pendingFalls[i] is
    // appended to by stageFallingBlockSchedule (host, GlobalTickThread, before coordinator.tick())
    // and drained by region i's FallingBlockFxSystem (during coordinator.tick()); resolvedFalls[i]
    // is the reverse channel, appended to by that same system and drained by
    // applyFallingBlockFalls (host, GlobalTickThread, after coordinator.tick()). The two sides
    // never touch a given list concurrently — single-owner, not thread-safe (§2).
    private final List<PendingFall>[] pendingFalls;
    private final List<ResolvedFall>[] resolvedFalls;
    /** Global schedule counter for {@link PendingFall#seq} (GlobalTickThread only). */
    private long nextFallSeq;

    // §2.5 sub-track D (fluids): per-region pending water ticks, routed by the chunk that owns
    // the position (regionForChunk). Staged on the GlobalTickThread (from the fluidTicks patch,
    // including re-entrantly while resolveFluidTicks applies its results through vanilla
    // setBlock) and drained only by resolveFluidTicks on that same thread — single-owner.
    private final List<PendingTick>[] pendingFluids;
    // Vanilla's LevelChunkTicks.ticksPerPosition: the (pos, type) keys of pendingFluids[i].
    private final Set<TickKey>[] pendingFluidKeys;
    // Built from vanilla's registries on the first resolve, then frozen (§2.7).
    private FluidProps fluidProps;

    private record TickKey(int x, int y, int z, int typeId) {}

    // §2.5 block scheduled ticks (BLOCK_TICKS_CARVED): region-owned queue + (pos, type) keys,
    // and vanilla's toRunThisTickSet (ticks drained this tick but not yet run) for
    // LevelTicks.willTickThisTick (repeaters, comparators, redstone torches).
    private final List<PendingTick>[] pendingBlockTicks;
    private final Set<TickKey>[] pendingBlockTickKeys;
    private final Set<TickKey> blockTicksToRun = new HashSet<>();

    // §2.5 block events (BLOCK_EVENTS_CARVED): per-region FIFO in global insertion order (seq),
    // deduped like vanilla's ObjectLinkedOpenHashSet<BlockEventData>.
    private record BlockEventKey(int x, int y, int z, int blockId, int a, int b) {}
    private record PendingBlockEvent(BlockEventKey key, long seq) {}
    private final java.util.ArrayDeque<PendingBlockEvent>[] pendingBlockEvents;
    private final Set<BlockEventKey>[] pendingBlockEventKeys;
    private long blockEventSeq;

    /** Single-region constructor (Phase 0–4 backward-compatible). */
    public LatticeServer() { this(1); }

    /**
     * Multi-region constructor. Each region gets its own store + scheduler.
     * Entity assignment: {@code entityId % numRegions}.
     */
    public LatticeServer(int numRegions) {
        if (numRegions < 1) throw new IllegalArgumentException("numRegions must be >= 1, got " + numRegions);
        this.numRegions    = numRegions;
        this.ownership     = new ChunkOwnership(numRegions);
        this.stores        = new ComponentStore[numRegions];
        this.schedulers    = new PhaseScheduler[numRegions];
        this.regions       = new Region[numRegions];
        this.blockSnapshots = new RegionBlockSnapshot[numRegions];
        this.coordinator   = new RegionCoordinator();
        @SuppressWarnings("unchecked")
        List<PendingFall>[] pendingFallsInit = new List[numRegions];
        @SuppressWarnings("unchecked")
        List<ResolvedFall>[] resolvedFallsInit = new List[numRegions];
        this.pendingFalls  = pendingFallsInit;
        this.resolvedFalls = resolvedFallsInit;
        @SuppressWarnings("unchecked")
        List<PendingTick>[] pendingFluidsInit = new List[numRegions];
        this.pendingFluids = pendingFluidsInit;
        @SuppressWarnings("unchecked")
        Set<TickKey>[] pendingFluidKeysInit = new Set[numRegions];
        this.pendingFluidKeys = pendingFluidKeysInit;
        @SuppressWarnings("unchecked")
        List<PendingTick>[] pendingBlockTicksInit = new List[numRegions];
        this.pendingBlockTicks = pendingBlockTicksInit;
        @SuppressWarnings("unchecked")
        Set<TickKey>[] pendingBlockTickKeysInit = new Set[numRegions];
        this.pendingBlockTickKeys = pendingBlockTickKeysInit;
        @SuppressWarnings("unchecked")
        java.util.ArrayDeque<PendingBlockEvent>[] pendingBlockEventsInit = new java.util.ArrayDeque[numRegions];
        this.pendingBlockEvents = pendingBlockEventsInit;
        @SuppressWarnings("unchecked")
        Set<BlockEventKey>[] pendingBlockEventKeysInit = new Set[numRegions];
        this.pendingBlockEventKeys = pendingBlockEventKeysInit;

        for (int i = 0; i < numRegions; i++) {
            stores[i]        = new ComponentStore();
            schedulers[i]    = new PhaseScheduler(stores[i]);
            regions[i]       = new Region(i, stores[i], schedulers[i]);
            blockSnapshots[i] = new RegionBlockSnapshot();
            pendingFalls[i]   = new ArrayList<>();
            resolvedFalls[i]  = new ArrayList<>();
            pendingFluids[i]  = new ArrayList<>();
            pendingFluidKeys[i] = new HashSet<>();
            pendingBlockTicks[i] = new ArrayList<>();
            pendingBlockTickKeys[i] = new HashSet<>();
            pendingBlockEvents[i] = new java.util.ArrayDeque<>();
            pendingBlockEventKeys[i] = new HashSet<>();
            coordinator.addRegion(regions[i]);
        }

        if (MOVEMENT_CARVED) {
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("live-movement", new LiveMovementSystem(),
                    LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
                // Each region's scheduler gets its own snapshot. The snapshot is reused each
                // tick (clear+capture cycles data in-place), so wiring once at construction
                // is correct. Per-region ownership: only that region's entities' chunks are
                // captured, keeping each snapshot's footprint minimal (§2.1).
                schedulers[i].setBlockSource(blockSnapshots[i]);
            }
        }
        if (AGE_CARVED) {
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("lifetime", new LifetimeSystem(),
                    LifetimeSystem.ACCESS, Phase.MOVEMENT, 100);
            }
        }
        if (PICKUP_CARVED) {
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("pickup-delay", new PickupDelaySystem(),
                    PickupDelaySystem.ACCESS, Phase.AI, 0);
            }
        }
        if (FIRE_CARVED) {
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("fire", new FireSystem(),
                    FireSystem.ACCESS, Phase.AI, 1);
            }
        }
        if (HEALTH_CARVED) {
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("health", new HealthSystem(),
                    HealthSystem.ACCESS, Phase.INPUT, 0);
            }
        }
        if (RUNS_ECS_PIPELINE) {
            // Oracle scenario layout:
            //   src = (0, -61, 8) — marker ICE block placed by latticeInitScenario at
            //                       (spawnChunkOriginX + 0, groundY-1, spawnChunkOriginZ + 8).
            //                       MC 26.1 default superflat: groundY=-60, groundY-1=-61; sz=8.
            //                       spawnChunk origin is (0,0) for flat worlds at the origin.
            //   tgt = (8, -61, 8) — item 6's standing block (initially GRASS, → ICE after tick 5).
            //                       After tick 5 item 6 slides at ice friction in both runs.
            // Both positions are in chunk 0 (x=0..15, z=0..15) — chunk 1 is never loaded.
            // Trigger tick 5 — matches the vanilla-only fallback guard in MinecraftServer.java
            // (which now fires only when RUNS_ECS_PIPELINE is false — see that field's javadoc).
            //
            // Registered whenever RUNS_ECS_PIPELINE, not only when BLOCK_WRITE_CARVED: every
            // carved-mode process needs this write to go through Commit so RegionBlockSnapshot
            // ownership (§2.1 step 3) doesn't depend on re-syncing from Level. BLOCK_WRITE_CARVED
            // still exists as the flag that makes this the explicit feature under test; when it's
            // off, this same system quietly does the identical job the raw MC-patch fallback used
            // to do, just Commit-native instead of a direct Level.setBlock.
            //
            // Registered on schedulers[0] ONLY. BlockCopySystem has ACCESS=OPAQUE and no entity
            // types, so the scheduler runs it exactly once per tick (serial, not per-entity).
            // Registering on all N schedulers would stage N duplicate writes to the same pos —
            // idempotent but wasteful. One region owns the write; applyBlockWrites drains all
            // regions, so the write is applied regardless of which region's scheduler holds it.
            //
            // Block snapshot dependency: src=(0,-61,8) is in chunk (0,0). All oracle entities are
            // also in chunk (0,0), so blockSnapshots[0] always covers that chunk (entity-driven
            // capture). The chunk-coverage constraint is a conscious simplification: empty-chunk
            // snapshot capture is item-4 (ownership-based) work, not item-2.
            BlockPos src = new BlockPos(0, -61, 8);
            BlockPos tgt = new BlockPos(8, -61, 8);
            schedulers[0].register("block-copy", new BlockCopySystem(src, tgt, 5L),
                BlockCopySystem.ACCESS, Phase.MOVEMENT, 10);
            // Wire the block snapshot to schedulers[0] if MOVEMENT_CARVED hasn't done it already.
            // MOVEMENT_CARVED wires all N schedulers in its own block above; when it's off but
            // some other carve made RUNS_ECS_PIPELINE true, schedulers[0] has no snapshot yet.
            if (!MOVEMENT_CARVED) {
                schedulers[0].setBlockSource(blockSnapshots[0]);
            }
        }
        if (MERGE_CARVED) {
            // Global cross-region resolver, not a per-region system — see MergeSystem javadoc.
            coordinator.setMergeResolver(new MergeSystem());
        }
        if (FALLING_BLOCK_CARVED) {
            // Registered on every region: a carved falling-block placement can land in any
            // region's chunks (regionForChunk), not just region 0 — unlike BlockCopySystem's
            // hardcoded oracle position, this mechanism has no single fixed owning region.
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("falling-block-fx", new FallingBlockFxSystem(pendingFalls[i], resolvedFalls[i]),
                    FallingBlockFxSystem.ACCESS, Phase.BLOCK_FX, 10);
                schedulers[i].setBlockSource(blockSnapshots[i]);
            }
        }
        // Density-driven split/merge policy (§1.6 live gate). Installed only when the flag is
        // set AND numRegions >= 2 so there are at least two pre-existing regions to work with.
        // See DYNAMIC_SPLIT_MERGE's javadoc for the full trigger design and honest-scope note.
        //
        // The policy is a pure function of the count snapshot and two boolean flags:
        // deterministic regardless of thread arrival order. The flags are only written from
        // the policy lambda, which runs on the GlobalTickThread inside coordinator.tick().
        if (DYNAMIC_SPLIT_MERGE && numRegions >= 2) {
            coordinator.setSplitMergePolicy((counts) -> {
                if (densityMergeShouldFire(counts, dynamicMergeFired)) {
                    dynamicMergeFired = true;
                    indexRebuildNeeded = true;
                    int rehomed = 0;
                    if (SPATIAL_REGIONS) {
                        ownership.merge(1, 0);
                        rehomed = rehomeChunkState();
                        if (CHECK_OWNERSHIP) checkChunkState();
                    }
                    System.out.println("[Lattice] density split/merge: MERGE fired at tick="
                        + dynamicPolicyTick + " region1Count=" + counts.get(1L)
                        + " rehomed=" + rehomed + " (threshold=" + MERGE_LOW_THRESHOLD + ")");
                    return java.util.List.of(
                        RegionCoordinator.SplitMergeDecision.merge(1L, 0L));
                }
                if (densitySplitShouldFire(counts, dynamicMergeFired, dynamicSplitFired)) {
                    if (SPATIAL_REGIONS) return spatialSplit(counts);
                    dynamicSplitFired = true;
                    indexRebuildNeeded = true;
                    System.out.println("[Lattice] density split/merge: SPLIT fired at tick="
                        + dynamicPolicyTick + " region0Count=" + counts.get(0L)
                        + " (threshold=" + SPLIT_HIGH_THRESHOLD + ")");
                    // regions[1] was deregistered by the merge but the object still exists
                    // (fixed-size array). splitRegion re-registers it and syncs tick counts.
                    // Odd-id entities move from region 0 back to region 1.
                    return java.util.List.of(
                        RegionCoordinator.SplitMergeDecision.split(0L, regions[1], eid -> eid % 2 != 0));
                }
                return java.util.List.of();
            });
        }
        // §3 mods: registered after every engine system, one fresh instance per region, then
        // validated against the engine set (an intra-phase conflict is a startup error). Unset
        // flag → nothing loaded, so every existing gate is untouched.
        // lattice.sharedModsDir: as modsDir, but replayDiff passes it to both runs (gates for
        // mods that change behaviour, where the oracle compares core counts, not carve vs vanilla).
        String modsDir = System.getProperty("lattice.modsDir", System.getProperty("lattice.sharedModsDir"));
        this.mods = modsDir == null ? io.github.mainulf.lattice.mod.LoadedMods.EMPTY
            : io.github.mainulf.lattice.mod.ModLoader.load(java.nio.file.Path.of(modsDir), LatticeServer.class.getClassLoader());
        if (modsDir != null) {
            for (PhaseScheduler s : schedulers) mods.install(s);
            System.out.println("[Lattice] mods loaded: "
                + mods.mods().stream().map(io.github.mainulf.lattice.mod.ModManifest::id).toList()
                + " systems=" + mods.systems().stream().map(io.github.mainulf.lattice.mod.ModSystemSpec::id).toList()
                + " regions=" + numRegions);
        }
        this.mirrorEntities = !mods.systems().isEmpty();
        INSTANCE = this;
    }

    // ── Tick ─────────────────────────────────────────────────────────────────

    /** Copy MC's live game rules into an MC-free snapshot keyed by rule id (booleans as 0/1). */
    static io.github.mainulf.lattice.ecs.GameRuleSnapshot freezeGameRules(net.minecraft.world.level.gamerules.GameRules rules) {
        java.util.Map<String, Integer> values = new java.util.HashMap<>();
        rules.availableRules().forEach(rule -> {
            Object v = rules.get(rule);
            if (v instanceof Boolean b) values.put(rule.id(), b ? 1 : 0);
            else if (v instanceof Integer i) values.put(rule.id(), i);
        });
        return io.github.mainulf.lattice.ecs.GameRuleSnapshot.of(values);
    }

    /**
     * Run one tick. {@code vanillaTick} wraps the current tick's vanilla server work
     * (e.g. {@code tickChildren(haveTime)}); it runs first on the <em>calling thread</em>
     * before any regional ECS work starts. This is the GlobalTickThread guarantee:
     * global MC state (player join, world save, console) is only touched from the
     * caller's thread, never from a coordinator pool thread.
     *
     * <p>After the global step the coordinator ticks all regions (axis A), each using
     * its own scheduler pool for intra-region fan-out (axis B).
     */
    public void tick(Runnable vanillaTick) {
        tick(vanillaTick, null);
    }

    /**
     * As {@link #tick(Runnable)}, freezing {@code liveRules} (B2, §2.7) after the global step and
     * before the regional step — systems see every change made by this tick's vanilla work
     * (commands, command blocks) and nothing made while they run.
     */
    public void tick(Runnable vanillaTick, net.minecraft.world.level.gamerules.GameRules liveRules) {
        if (DYNAMIC_SPLIT_MERGE) dynamicPolicyTick++;
        vanillaTick.run();   // global step — always on the calling thread
        regionalStep(liveRules);
        endTick();
    }

    /**
     * Live path: the global step only. The regional step runs inside it, from the overworld's
     * {@link #liveAfterEntities} hook — still on the calling thread's stack, which blocks until
     * the regions finish, so no vanilla work ever runs concurrently with a region.
     */
    public void tickLive(Runnable vanillaTick) {
        if (DYNAMIC_SPLIT_MERGE) dynamicPolicyTick++;
        long t0 = System.nanoTime();
        latticeTickNanos = 0;
        vanillaTick.run();
        endTick();
        if (ticksRun > BENCH_WARMUP) {
            benchTicks++;
            benchTickNanos += System.nanoTime() - t0;
            benchLatticeNanos += latticeTickNanos;
            benchStepNanos += lastStepNanos;
        }
    }

    // ── M5 live benchmark accounting (after a warm-up, so JIT and chunk loading settle) ──
    private static final int BENCH_WARMUP = Integer.getInteger("lattice.benchWarmup", 60);
    private long latticeTickNanos, benchTicks, benchTickNanos, benchLatticeNanos, benchStepNanos;

    /**
     * One line for the benchmark harness: average whole-tick time, Lattice's share of it (mirror +
     * regional step + write-back) and the parallel regional step alone, in ms per tick.
     */
    public String benchReport() {
        double n = StrictMath.max(1, benchTicks);
        return String.format(java.util.Locale.ROOT,
            "[Lattice] bench ticks=%d mspt=%.3f lattice=%.3f step=%.3f entities=%d regions=%d schedCores=%d",
            benchTicks, benchTickNanos / n / 1e6, benchLatticeNanos / n / 1e6, benchStepNanos / n / 1e6,
            info.ecsEntities(), numRegions, schedulerCores);
    }

    // ── §3 lifecycle + commands (M3) ─────────────────────────────────────────

    private long ticksRun;
    private long lastStepNanos;
    private int schedulerCores = 1;

    private void endTick() {
        ticksRun++;
        if (!mods.hooks().tickEnd().isEmpty()) {
            io.github.mainulf.lattice.mod.ModHooks.fire(mods.hooks().tickEnd(), info, "tick-end");
        }
    }

    /** MC-free read-only server view handed to mod hooks and commands. */
    private final io.github.mainulf.lattice.mod.ServerInfo info = new io.github.mainulf.lattice.mod.ServerInfo() {
        @Override public long tick() { return ticksRun; }
        @Override public int regions() { return numRegions; }
        @Override public int schedulerCores() { return schedulerCores; }
        @Override public int ecsEntities() {
            int n = 0;
            for (int i = 0; i < numRegions; i++) n += stores[i].entityCount();
            return n;
        }
        @Override public long lastStepNanos() { return lastStepNanos; }
        @Override public List<String> mods() {
            return mods.mods().stream().map(io.github.mainulf.lattice.mod.ModManifest::id).toList();
        }
    };

    public io.github.mainulf.lattice.mod.ServerInfo info() { return info; }

    /** Server finished starting: fire every mod's started hook (global thread). */
    public static void fireServerStarted() {
        LatticeServer inst = INSTANCE;
        if (inst != null) io.github.mainulf.lattice.mod.ModHooks.fire(inst.mods.hooks().started(), inst.info, "server-started");
    }

    /** Server stopping: fire every mod's stopping hook (global thread). */
    public static void fireServerStopping() {
        LatticeServer inst = INSTANCE;
        if (inst != null) io.github.mainulf.lattice.mod.ModHooks.fire(inst.mods.hooks().stopping(), inst.info, "server-stopping");
    }

    private static final java.util.Map<Object, Boolean> COMMANDS_DONE =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * Register {@code /lattice} and every mod command into {@code dispatcher} (once per
     * dispatcher — vanilla rebuilds it on {@code /reload}). A mod command whose name is already
     * taken (by vanilla or another mod) is a startup error.
     */
    public static void registerCommands(com.mojang.brigadier.CommandDispatcher<net.minecraft.commands.CommandSourceStack> dispatcher) {
        LatticeServer inst = INSTANCE;
        if (inst == null || COMMANDS_DONE.putIfAbsent(dispatcher, Boolean.TRUE) != null) return;
        dispatcher.register(net.minecraft.commands.Commands.literal("lattice")
            .executes(ctx -> {
                io.github.mainulf.lattice.mod.ServerInfo s = inst.info;
                ctx.getSource().sendSuccess(() -> net.minecraft.network.chat.Component.literal(String.format(
                    "Lattice: tick %d | regions %d x %d cores | ECS entities %d | last step %.3f ms | mods %s",
                    s.tick(), s.regions(), s.schedulerCores(), s.ecsEntities(), s.lastStepNanos() / 1e6, s.mods())), false);
                return 1;
            }));
        for (io.github.mainulf.lattice.mod.ModCommand c : inst.mods.hooks().commands()) {
            if (dispatcher.getRoot().getChild(c.name()) != null) {
                throw new IllegalStateException("Mod '" + c.modId() + "' command '/" + c.name()
                    + "' collides with an existing command");
            }
            com.mojang.brigadier.Command<net.minecraft.commands.CommandSourceStack> noArgs =
                ctx -> c.handler().run(invocation(inst, ctx.getSource(), ""));
            dispatcher.register(net.minecraft.commands.Commands.literal(c.name())
                .requires(net.minecraft.commands.Commands.hasPermission(permissionCheck(c.permission())))
                .executes(noArgs)
                .then(net.minecraft.commands.Commands.argument("args",
                        com.mojang.brigadier.arguments.StringArgumentType.greedyString())
                    .executes(ctx -> c.handler().run(invocation(inst, ctx.getSource(),
                        com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "args").trim())))));
        }
    }

    private static net.minecraft.server.permissions.PermissionCheck permissionCheck(int level) {
        return switch (level) {
            case 0 -> net.minecraft.commands.Commands.LEVEL_ALL;
            case 1 -> net.minecraft.commands.Commands.LEVEL_MODERATORS;
            case 2 -> net.minecraft.commands.Commands.LEVEL_GAMEMASTERS;
            case 3 -> net.minecraft.commands.Commands.LEVEL_ADMINS;
            default -> net.minecraft.commands.Commands.LEVEL_OWNERS;
        };
    }

    private static io.github.mainulf.lattice.mod.CommandInvocation invocation(
            LatticeServer inst, net.minecraft.commands.CommandSourceStack src, String args) {
        return new io.github.mainulf.lattice.mod.CommandInvocation() {
            @Override public String sender() { return src.getTextName(); }
            @Override public boolean isPlayer() { return src.getPlayer() != null; }
            @Override public String args() { return args; }
            @Override public void reply(String message) {
                src.sendSuccess(() -> net.minecraft.network.chat.Component.literal(message), false);
            }
            @Override public io.github.mainulf.lattice.mod.ServerInfo server() { return inst.info; }
        };
    }

    private List<? extends Entity> liveOwned = List.of();

    // §3 entity API: vanilla-owned entities mirrored into the stores each live tick, for mod
    // systems. The mirrored record instances are kept so write-back can tell, by identity, which
    // components a system replaced.
    private final boolean mirrorEntities;
    private final List<Entity> mirrored = new ArrayList<>();
    private Position[] mirroredPos = new Position[0];
    private Velocity[] mirroredVel = new Velocity[0];
    private Health[] mirroredHealth = new Health[0];
    private Set<Long> mirroredIds = new HashSet<>();
    private long mirrorWrites;

    /** Whether the live hooks should hand {@link #liveAfterEntities} the vanilla-owned entities. */
    public static boolean mirrorsEntities() {
        LatticeServer inst = INSTANCE;
        return inst != null && inst.mirrorEntities;
    }

    /** Entity writes applied back to MC by the §3 entity API so far (diagnostic). */
    public long mirrorWrites() { return mirrorWrites; }

    /**
     * Live hook, overworld, just before vanilla's entity loop: sync exactly the entities Lattice
     * owns that the loop is about to tick (the patch applies vanilla's own ticking predicate).
     */
    public static void liveBeforeEntities(Level level, List<? extends Entity> owned, Iterable<Long> loadedChunkKeys) {
        LatticeServer inst = INSTANCE;
        if (inst == null) return;
        inst.liveOwned = owned;
        long t0 = System.nanoTime();
        if (RUNS_ECS_PIPELINE) inst.syncFromMC(owned, level, SPATIAL_REGIONS ? loadedChunkKeys : null);
        inst.latticeTickNanos += System.nanoTime() - t0;
    }

    /**
     * Live hook, overworld, after vanilla's entity loop and before block entities (so hoppers see
     * post-move items, as in vanilla): the regional step, then write-back.
     */
    public static void liveAfterEntities(Level level, net.minecraft.world.level.gamerules.GameRules rules,
                                         List<? extends Entity> vanillaOwned) {
        LatticeServer inst = INSTANCE;
        if (inst == null) return;
        long t0 = System.nanoTime();
        try {
            inst.afterEntities(level, rules, vanillaOwned);
        } finally {
            inst.latticeTickNanos += System.nanoTime() - t0;
        }
    }

    private void afterEntities(Level level, net.minecraft.world.level.gamerules.GameRules rules,
                               List<? extends Entity> vanillaOwned) {
        LatticeServer inst = this;
        if (inst.mirrorEntities && vanillaOwned != null) inst.mirrorVanillaEntities(vanillaOwned);
        if (MOVEMENT_CARVED) inst.refreshVanillaMotion(inst.liveOwned);
        inst.regionalStep(rules);
        if (RUNS_ECS_PIPELINE) inst.applyToMC(inst.liveOwned, level);
        if (inst.mirrorEntities) inst.applyMirrored();
        if (SPATIAL_REGIONS && (RUNS_ECS_PIPELINE || inst.mirrorEntities)) inst.repartitionBySpatialChunk();
        inst.liveOwned = List.of();
    }

    /**
     * §3 entity API: copy every vanilla-owned entity the overworld just ticked (mobs, players,
     * and items when no item carve is on) into the stores — {@link EntityKind} once,
     * {@link Position}, {@link Velocity} and {@link Health} fresh each tick. Components a mod
     * attached persist while the entity lives; one that stops being ticked is killed.
     */
    private void mirrorVanillaEntities(List<? extends Entity> entities) {
        int n = entities.size();
        if (mirroredPos.length < n) {
            int cap = Math.max(n, mirroredPos.length * 2);
            mirroredPos = new Position[cap];
            mirroredVel = new Velocity[cap];
            mirroredHealth = new Health[cap];
        }
        mirrored.clear();
        Set<Long> now = new HashSet<>(n * 2);
        for (Entity e : entities) {
            long id = e.getId();
            now.add(id);
            ComponentStore s = stores[SPATIAL_REGIONS ? routeNewSpatially(e) : regionFor(id)];
            if (!s.has(id, EntityKind.class)) s.spawn(id, kindOf(e));
            Vec3 v = e.getDeltaMovement();
            Position p = new Position(e.getX(), e.getY(), e.getZ());
            Velocity vel = new Velocity(v.x, v.y, v.z);
            s.set(id, p);
            s.set(id, vel);
            Health h = null;
            if (e instanceof net.minecraft.world.entity.LivingEntity le) {
                h = new Health(le.getHealth(), le.getMaxHealth());
                s.set(id, h);
            }
            int k = mirrored.size();
            mirrored.add(e);
            mirroredPos[k] = p;
            mirroredVel[k] = vel;
            mirroredHealth[k] = h;
        }
        for (long id : mirroredIds) {
            if (!now.contains(id)) stores[regionFor(id)].kill(id);
        }
        mirroredIds = now;
    }

    /**
     * Write back what mod systems changed on mirrored entities — any component instance that is
     * no longer the one {@link #mirrorVanillaEntities} put there. Players are never written.
     */
    private void applyMirrored() {
        for (int k = 0; k < mirrored.size(); k++) {
            Entity e = mirrored.get(k);
            if (e.isRemoved() || e instanceof net.minecraft.world.entity.player.Player) continue;
            long id = e.getId();
            ComponentStore s = stores[regionFor(id)];
            Position p = s.get(id, Position.class);
            if (p != null && p != mirroredPos[k]) {
                e.setPos(p.x(), p.y(), p.z());
                mirrorWrites++;
            }
            Velocity v = s.get(id, Velocity.class);
            if (v != null && v != mirroredVel[k]) {
                e.setDeltaMovement(v.dx(), v.dy(), v.dz());
                e.hurtMarked = true;   // send the new motion to clients
                mirrorWrites++;
            }
            Health h = s.get(id, Health.class);
            if (h != null && h != mirroredHealth[k] && e instanceof net.minecraft.world.entity.LivingEntity le) {
                le.setHealth(h.value());
                mirrorWrites++;
            }
        }
        mirrored.clear();
        Arrays.fill(mirroredPos, null);
        Arrays.fill(mirroredVel, null);
        Arrays.fill(mirroredHealth, null);
    }

    private static final Map<net.minecraft.world.entity.EntityType<?>, String> TYPE_KEYS = new java.util.concurrent.ConcurrentHashMap<>();

    static EntityKind kindOf(Entity e) {
        int f = 0;
        if (e instanceof ItemEntity) f |= EntityKind.ITEM;
        if (e instanceof net.minecraft.world.entity.LivingEntity) f |= EntityKind.LIVING;
        if (e instanceof net.minecraft.world.entity.player.Player) f |= EntityKind.PLAYER;
        if (e instanceof net.minecraft.world.entity.Mob) f |= EntityKind.MOB;
        if (e instanceof net.minecraft.world.entity.monster.Enemy) f |= EntityKind.MONSTER;
        String type = TYPE_KEYS.computeIfAbsent(e.getType(),
            t -> net.minecraft.world.entity.EntityType.getKey(t).toString());
        return new EntityKind(type, f);
    }

    private static final ItemPhysics ITEM_PHYSICS = new ItemPhysics();
    private static final ItemPhysics VANILLA_MOTION = new ItemPhysics(true);

    /** Called on the server thread. An item spawned after capture must also tick normally. */
    public static boolean movesItem(ItemEntity item) {
        LatticeServer server = INSTANCE;
        if (!MOVEMENT_CARVED || server == null || !owns(item)) return false;
        long id = item.getId();
        ItemPhysics physics = server.stores[server.regionFor(id)].get(id, ItemPhysics.class);
        return physics != null && !physics.vanilla();
    }

    private void refreshVanillaMotion(List<? extends Entity> items) {
        for (Entity item : items) {
            long id = item.getId();
            ComponentStore store = stores[regionFor(id)];
            ItemPhysics physics = store.get(id, ItemPhysics.class);
            if (physics == null || !physics.vanilla()) continue;
            Vec3 v = item.getDeltaMovement();
            store.set(id, new Position(item.getX(), item.getY(), item.getZ()));
            store.set(id, new Velocity(v.x, v.y, v.z));
        }
    }

    private void regionalStep(net.minecraft.world.level.gamerules.GameRules liveRules) {
        if (liveRules != null) {
            io.github.mainulf.lattice.ecs.GameRuleSnapshot rules = freezeGameRules(liveRules);
            if (!gameRulesLogged) {
                gameRulesLogged = true;
                System.out.println("[Lattice] game rules frozen per tick: " + rules.values().size() + " rules");
            }
            coordinator.setGameRules(rules);
        }
        long stepStart = System.nanoTime();
        coordinator.tick();  // regional ECS — possibly parallel (axis A)
        lastStepNanos = System.nanoTime() - stepStart;
        // When the policy fired a split or merge this tick, rebuild the entity→region
        // routing index so syncFromMC correctly routes entities in the next tick.
        // The rebuild scans stores[0..numRegions-1]; after a merge, stores[dissolved] is
        // empty (entities were killed during migration), so the scan is correct.
        if (indexRebuildNeeded) {
            rebuildEntityRegionIndex();
            indexRebuildNeeded = false;
        }
    }

    // ── MC ↔ ECS sync ────────────────────────────────────────────────────────

    /**
     * Sync current MC entity positions/velocities into the ECS stores.
     * Each entity is routed to its owning region via {@code entityId % numRegions}.
     * Call BEFORE {@link #tick(Runnable)} so the MOVEMENT-phase snapshot sees fresh data.
     * Safe to call every tick — idempotent for existing entities.
     *
     * <p>When {@link #MOVEMENT_CARVED} or {@link #BLOCK_WRITE_CARVED} is set, each region's
     * {@link RegionBlockSnapshot} is captured from the live {@code Level} on this (global tick)
     * thread before ECS systems run, covering only the chunks occupied by that region's entities.
     * Systems read block data via {@link io.github.mainulf.lattice.ecs.View#blocks()} — no ECS
     * component pre-flattening. This is the genuine §2.1 Layer-2 cleanse with per-region snapshot
     * ownership. {@link BlockCopySystem} requires a captured snapshot to read the marker ICE
     * block's state ID at its source position.
     *
     * <p>Backward-compatible single-arg form: chunk coverage is entity-occupied chunks only.
     * Prefer {@link #syncFromMC(Iterable, Level, Iterable)} when a loaded-chunk key set is
     * available so that ownership-based snapshot capture (item-4) includes ALL loaded chunks a
     * region owns, not just entity-occupied ones.
     */
    public void syncFromMC(Iterable<? extends Entity> entities) {
        syncFromMC(entities, null, null);
    }

    /**
     * Sync current MC entity positions/velocities into the ECS stores, with full ownership-based
     * snapshot capture when {@link #SPATIAL_REGIONS} is active (item-4 step 1).
     *
     * <p>When {@code allLoadedChunkKeys} is non-null, each packed chunk key in the iterable is
     * routed via {@link #regionForChunk} to include that chunk in the owning region's snapshot.
     * This ensures a region's snapshot covers every loaded chunk it owns, not just the entity-
     * occupied subset. The caller (the MC patch) is responsible for supplying the loaded chunk
     * key set from {@code serverLevel.getChunkSource().chunkMap.latticeVisibleChunkKeys()}.
     *
     * <p>When {@code allLoadedChunkKeys} is null or {@link #SPATIAL_REGIONS} is not set,
     * behaviour is identical to {@link #syncFromMC(Iterable)}: coverage is entity-occupied only.
     *
     * @param entities            MC entities to sync into ECS
     * @param levelHint           Level to use for snapshot capture when entity list is empty;
     *                            may be null (no snapshot capture if no entities and no hint)
     * @param allLoadedChunkKeys  packed chunk keys of all loaded chunks (for ownership-based
     *                            capture); may be null (disables item-4 coverage extension)
     */
    public void syncFromMC(Iterable<? extends Entity> entities,
                           Level levelHint,
                           Iterable<Long> allLoadedChunkKeys) {
        if (MOVEMENT_CARVED || PICKUP_CARVED || HEALTH_CARVED || BLOCK_WRITE_CARVED || MERGE_CARVED) {
            // First pass: collect entities, partition chunk keys by region.
            List<Entity> entityList = new ArrayList<>();
            @SuppressWarnings("unchecked")
            Set<Long>[] chunkKeysByRegion = new Set[numRegions];
            for (int i = 0; i < numRegions; i++) chunkKeysByRegion[i] = new HashSet<>();
            Level level = levelHint;
            if (level != null && cachedMinY == Integer.MIN_VALUE) {
                cachedMinY = level.getMinY();
            }
            for (Entity e : entities) {
                // Lattice owns items only (see owns()); mobs, players, TNT and falling blocks
                // are never seeded, so no item system ever moves or writes back to them.
                if (!(e instanceof ItemEntity)) continue;
                entityList.add(e);
                if (level == null) {
                    level = e.level();
                    if (cachedMinY == Integer.MIN_VALUE) cachedMinY = level.getMinY();
                }
                int ri = SPATIAL_REGIONS ? routeNewSpatially(e) : regionFor(e.getId());
                chunkKeysByRegion[ri].add(ChunkPos.pack(
                        SectionPos.blockToSectionCoord(Mth.floor(e.getX())),
                        SectionPos.blockToSectionCoord(Mth.floor(e.getZ()))));
            }

            // Item-4: ownership-based snapshot capture — when SPATIAL_REGIONS is on and the
            // caller provides the full loaded-chunk key set, route every key to its owning
            // region. This ensures a region's snapshot covers every chunk it owns, not just the
            // subset occupied by entities this tick. The MC iteration happens in the patch, so
            // LatticeServer stays MC-type-free for this path.
            if (SPATIAL_REGIONS && allLoadedChunkKeys != null) {
                for (long key : allLoadedChunkKeys) {
                    int cx = ChunkPos.getX(key);
                    int cz = ChunkPos.getZ(key);
                    int ri = regionForChunk(cx, cz);
                    chunkKeysByRegion[ri].add(key);
                }
            }

            // §2.1 step 2: owned storage — call beginTick() instead of clear() so that block
            // writes applied to the owned snapshot in the previous tick survive into this tick.
            // capture() is still called for height-map re-reads and to seed sections for chunks
            // not yet in owned storage. For already-owned sections the capture() overwrite is
            // safe: applyBlockWrites already mirrored engine writes to MC, so the re-read from
            // MC returns the same value the engine last wrote.
            for (int i = 0; i < numRegions; i++) {
                blockSnapshots[i].beginTick();
                if (level != null && !chunkKeysByRegion[i].isEmpty())
                    blockSnapshots[i].capture(level, chunkKeysByRegion[i]);
            }

            Set<Long> liveIds = new HashSet<>();
            for (Entity e : entityList) liveIds.add((long) e.getId());
            reconcileEntityLifecycle(liveIds);

            // Second pass: sync positions/velocities and seed per-entity components.
            // §2.3 authority flip: once an entity is known to ECS, Position and Velocity are
            // engine-owned. Only seed them on first encounter; subsequent MC reads are ignored
            // so stale MC values cannot reset what ECS computed. Mirrors the seedAgeOnce/
            // seedPickupDelayOnce/etc. pattern. The entity is still registered (spawn with no
            // components) so that other per-entity calls below have a valid store entry.
            for (Entity e : entityList) {
                Vec3 v = e.getDeltaMovement();
                long id = e.getId();
                // Register entity in the store (no-op if already exists).
                ComponentStore store = stores[regionFor(id)];
                store.spawn(id);
                if (!store.has(id, ItemPhysics.class)) {
                    store.set(id, ITEM_PHYSICS);
                    store.set(id, kindOf(e));
                }
                if (MOVEMENT_CARVED && !ORACLE_HOST) {
                    var box = e.getBoundingBox().expandTowards(v);
                    RegionBlockSnapshot snapshot = blockSnapshots[regionFor(id)];
                    if (!ItemPhysics.flatPath(snapshot, e.getY(), box.minX, box.minZ, box.maxX, box.maxZ)
                            || !snapshot.covers(box.minX, box.minZ, box.maxX, box.maxZ)) {
                        store.set(id, VANILLA_MOTION);
                    }
                }
                if (MOVEMENT_CARVED && !store.get(id, ItemPhysics.class).vanilla()) {
                    seedPositionOnce(id, e.getX(), e.getY(), e.getZ());
                    seedVelocityOnce(id, v.x, v.y, v.z);
                } else {
                    // Vanilla still moves the item: mirror, never write back.
                    store.set(id, new Position(e.getX(), e.getY(), e.getZ()));
                    store.set(id, new Velocity(v.x, v.y, v.z));
                }
                syncFluidStatus(e);
                seedAgeOnce(e);
                seedPickupDelayOnce(e);
                seedFireTicksOnce(e);
                seedHealthOnce(e);
                syncCactusContact(e);
                seedMergeComponentsOnce(e);
                mirrorMergeTarget(e);
            }
        } else {
            for (Entity e : entities) {
                if (cachedMinY == Integer.MIN_VALUE) cachedMinY = e.level().getMinY();
                Vec3 v = e.getDeltaMovement();
                syncEntity(e.getId(), e.getX(), e.getY(), e.getZ(), v.x, v.y, v.z);
                seedAgeOnce(e);
                seedPickupDelayOnce(e);
                seedFireTicksOnce(e);
                seedHealthOnce(e);
            }
        }
    }

    /**
     * Write ECS-computed positions and velocities back to MC entities.
     * Each entity is read from its owning region's store.
     * Call AFTER {@link #tick(Runnable)} so entities reflect the committed values.
     */
    public void applyToMC(Iterable<? extends Entity> entities) {
        applyToMC(entities, null);
    }

    /** As {@link #applyToMC(Iterable)}; {@code levelHint} receives block writes when no entity is given. */
    public void applyToMC(Iterable<? extends Entity> entities, Level levelHint) {
        Level level = levelHint;
        for (Entity e : entities) {
            if (level == null) level = e.level();
            long id      = e.getId();
            int  ri      = regionFor(id);
            Position pos = stores[ri].get(id, Position.class);
            Velocity vel = stores[ri].get(id, Velocity.class);
            if (MOVEMENT_CARVED) {
                if (pos != null) e.setPos(pos.x(), pos.y(), pos.z());
                if (vel != null) e.setDeltaMovement(vel.dx(), vel.dy(), vel.dz());
            }
            if (e instanceof ItemEntity item) {
                // Write ECS pickup-delay back so vanilla pickup check (pickupDelay == 0) sees
                // the current value. Called before tickNonPassenger so the check is current.
                if (PICKUP_CARVED) {
                    PickupDelay pd = stores[ri].get(id, PickupDelay.class);
                    if (pd != null) item.setPickUpDelay(pd.value());
                }
                // Write ECS fire-ticks back so vanilla on-fire flag and damage checks are current.
                if (FIRE_CARVED) {
                    FireTicks ft = stores[ri].get(id, FireTicks.class);
                    if (ft != null) e.setRemainingFireTicks(ft.value());
                }
                // Write ECS health back; discard if health <= 0 (fire destroyed the item).
                if (HEALTH_CARVED) {
                    ItemHealth h = stores[ri].get(id, ItemHealth.class);
                    if (h != null) {
                        try { ITEM_HEALTH_FIELD.setInt(e, h.value()); }
                        catch (IllegalAccessException ex) { throw new RuntimeException("Cannot write ItemEntity.health", ex); }
                        if (h.value() <= 0) {
                            item.getItem().onDestroyed(item);
                            item.discard();
                            stores[ri].kill(id);
                        }
                    }
                    // Void kill: item fell below the world (§2.9). Guard in Entity.checkBelowWorld()
                    // prevents vanilla from discarding first; ECS position is authoritative here
                    // (MovementSystem already ran). Uses pos.y() not e.getY() so the value is
                    // consistent with what applyToMC wrote via setPos above.
                    // cachedMinY is seeded by syncFromMC on the first entity seen; safe to use
                    // here because applyToMC always follows syncFromMC in the server loop.
                    if (!item.isRemoved() && pos != null && pos.y() < cachedMinY - 64) {
                        item.discard();
                        stores[ri].kill(id);
                    }
                }
                // Write ECS age back so a save, or a re-seed after the item leaves and re-enters
                // ticking range, carries the engine's age rather than the frozen MC one.
                if (AGE_CARVED) {
                    Age a = stores[ri].get(id, Age.class);
                    if (a != null && item instanceof ItemTargetAccess t) t.latticeSetAge(a.value());
                }
                // If LifetimeSystem staged Despawn, mirror the removal to MC and clean up ECS.
                if (AGE_CARVED && stores[ri].has(id, Despawn.class)) {
                    e.discard();
                    stores[ri].kill(id);
                }
                // If MergeSystem staged a result this tick, mirror it to MC: either the item
                // was fully absorbed (MergeDissolved — discard + kill, mirroring Despawn above)
                // or it survives with an updated stack count (absorber, or a partial-merge donor).
                if (MERGE_CARVED) {
                    if (stores[ri].has(id, MergeDissolved.class)) {
                        if (!item.isRemoved()) item.discard();
                        stores[ri].kill(id);
                    } else {
                        StackCount sc = stores[ri].get(id, StackCount.class);
                        if (sc != null && sc.count() != item.getItem().getCount()) {
                            item.setItem(item.getItem().copyWithCount(sc.count()));
                        }
                    }
                }
            }
        }
        // §2.1 block writes: drain each region's staged block-state writes and apply them to the
        // live Level. The opaque blockStateId is translated back to a BlockState here (the
        // MC-aware host), keeping the kernel MC-free. Applied in the scheduler's deterministic
        // (priority, systemId, position) order — last writer wins per position.
        applyBlockWrites(level);
        // §2.5 sub-track D: apply this tick's Lattice-resolved falling-block fires.
        if (FALLING_BLOCK_CARVED) applyFallingBlockFalls(level);
    }

    /**
     * Translate and apply this tick's staged block-state writes (§2.1) to both the live
     * {@code Level} and the engine's owned block storage.
     *
     * <p>The kernel stages opaque palette IDs via {@link Commit#setBlock}; this is the sole
     * place the ID is mapped back to a {@code BlockState} (via
     * {@link net.minecraft.world.level.block.Block#stateById}), so the {@code ecs} package
     * never sees an MC type.
     *
     * <p>Writes are applied to two places in this order:
     * <ol>
     *   <li><b>MC Level</b> — keeps vanilla's world state consistent with what the engine wrote,
     *       so the replayDiff comparison baseline is correct.</li>
     *   <li><b>Every region's owned storage</b> ({@link RegionBlockSnapshot#applyBlockWrite}) —
     *       makes the engine's own block view authoritative for the written position, so future
     *       ticks read from engine-owned storage without an MC round-trip (§2.1 deep cleanse
     *       step 2).</li>
     * </ol>
     *
     * <p><b>Why every region, not just the writing region's:</b> block state is logically global
     * — more than one region can independently capture the same chunk into its own
     * {@code RegionBlockSnapshot} (e.g. the static {@code entityId % numRegions} partition puts
     * every region's entities in the same single-chunk oracle scenario, so every region captures
     * chunk 0 on its own). Once step 3 stops re-syncing already-owned sections from {@code Level},
     * a region that captured the target section before this write would never see the mutation
     * again if only the staging region's snapshot were updated — it has no other path back to
     * the truth. Applying to all regions keeps the engine's view globally consistent without
     * requiring the full cross-region deferred-message path (§2.8) for this simpler case.
     *
     * <p>No-op when no level is available or no writes were staged.
     */
    private void applyBlockWrites(Level level) {
        if (level == null) return;
        for (int i = 0; i < numRegions; i++) {
            for (BlockWrite w : schedulers[i].drainBlockWrites()) {
                BlockPos p = w.pos();
                // 1. Apply to MC Level (keeps vanilla comparison baseline correct).
                level.setBlock(
                    new net.minecraft.core.BlockPos(p.x(), p.y(), p.z()),
                    net.minecraft.world.level.block.Block.stateById(w.blockStateId()),
                    net.minecraft.world.level.block.Block.UPDATE_ALL);
                // 2. Apply to every region's owned snapshot (§2.1 step 2 — owned storage).
                for (int ri = 0; ri < numRegions; ri++) {
                    blockSnapshots[ri].applyBlockWrite(p.x(), p.y(), p.z(), w.blockStateId());
                }
            }
        }
    }

    /**
     * Apply this tick's Lattice-resolved falling-block fires (§2.5 sub-track D): call the real
     * vanilla {@code FallingBlockEntity.fall} for each position {@link FallingBlockFxSystem}
     * determined is due and still eligible, then sync every region's owned snapshot to match —
     * mirrors {@link #applyBlockWrites}, since block state is logically global (a carved
     * placement's chunk may be captured by more than one region's snapshot).
     *
     * <p>{@code FallingBlockEntity.fall(level, pos, state)} is exactly the call vanilla's own
     * {@code FallingBlock.tick()} makes — it both mutates the source position (to whatever fluid
     * was there, usually air) and spawns the entity in one call, so the visible effect is
     * identical to vanilla; only the decision of <em>when</em> and via <em>which thread</em> has
     * moved to the region-owned queue.
     */
    private void applyFallingBlockFalls(Level level) {
        if (level == null) return;
        // Vanilla drains every chunk's due ticks in one global (triggerTick, priority,
        // subTickOrder) order, so the entity ids the falls take follow schedule order, not
        // region index: merge the regions' lists by seq (each list keeps its own order — the
        // resolver's same-tick fixpoint may legitimately reorder within a region).
        int[] head = new int[numRegions];
        while (true) {
            int i = -1;
            for (int j = 0; j < numRegions; j++) {
                if (head[j] < resolvedFalls[j].size() && (i < 0
                        || resolvedFalls[j].get(head[j]).seq() < resolvedFalls[i].get(head[i]).seq())) {
                    i = j;
                }
            }
            if (i < 0) break;
            {
                ResolvedFall r = resolvedFalls[i].get(head[i]++);
                net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(r.x(), r.y(), r.z());
                net.minecraft.world.level.block.state.BlockState state =
                    net.minecraft.world.level.block.Block.stateById(r.sourceStateId());
                net.minecraft.world.entity.item.FallingBlockEntity entity =
                    net.minecraft.world.entity.item.FallingBlockEntity.fall(level, pos, state);
                // Vanilla fires FallingBlock.tick() from LevelTicks, which runs (via
                // ServerLevel.tick()) BEFORE that same tick's entity-tick pass — so a
                // freshly-spawned FallingBlockEntity already gets one tick of its own gravity
                // this same tick. This resolution happens after coordinator.tick(), i.e. after
                // this tick's entity-tick pass already ran, so the entity would otherwise miss
                // that tick and lag vanilla's position/velocity by exactly one tick forever.
                // Ticking it once here reproduces the tick it would have received had Lattice's
                // decision been visible earlier in the pipeline.
                if (level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
                    serverLevel.tickNonPassenger(entity);
                }
                int newStateId = net.minecraft.world.level.block.Block.getId(
                    state.getFluidState().createLegacyBlock());
                // Only snapshots that captured the chunk: a write into an uncaptured one would
                // create an all-air section that its later capture (putIfAbsent) keeps.
                int fcx = Math.floorDiv(r.x(), 16), fcz = Math.floorDiv(r.z(), 16);
                for (int ri = 0; ri < numRegions; ri++) {
                    if (blockSnapshots[ri].hasChunk(fcx, fcz)) {
                        blockSnapshots[ri].applyBlockWrite(r.x(), r.y(), r.z(), newStateId);
                    }
                }
            }
        }
        for (int i = 0; i < numRegions; i++) resolvedFalls[i].clear();
    }

    // ── Hash ─────────────────────────────────────────────────────────────────

    /**
     * Hash the current ECS world state across all regions. Entity IDs are merged globally
     * in sorted order, matching the single-store baseline when numRegions == 1.
     */
    @SafeVarargs
    public final long worldStateHash(Class<? extends Component>... componentTypes) {
        return WorldStateHasher.hash(Arrays.asList(stores), componentTypes);
    }

    // ── Configuration ─────────────────────────────────────────────────────────

    /**
     * Re-partition entities across regions based on their spatial {@link Position} component,
     * using the given assigner. Delegates to {@link RegionCoordinator#repartitionByPosition}.
     *
     * <p>This is the live-server complement to the static {@code entityId % numRegions}
     * initial assignment — call between ticks to keep entities in their spatially-correct
     * region as they move. The first such call replaces the ID-hash partition with a
     * position-driven one; subsequent calls are idempotent when entities are already placed.
     *
     * <p>Inbox transfer is the caller's responsibility: if inbox-consuming entities migrate,
     * use {@link Region#takePendingInbox()} and {@link Region#deliverMessages} to avoid
     * stranding staged messages. Entities that do not consume inbox (the common case for
     * movers like item entities) require no inbox transfer — the inbox for staying consumers
     * remains intact.
     *
     * @see RegionCoordinator#repartitionByPosition(Function)
     */
    public void repartitionByPosition(Function<Position, Long> assigner) {
        coordinator.repartitionByPosition(assigner);
        // Rebuild entity→region routing map from post-repartition store contents.
        entityRegionIndex.clear();
        for (int i = 0; i < numRegions; i++) {
            for (long eid : stores[i].entityIds()) {
                entityRegionIndex.put(eid, i);
            }
        }
    }

    /**
     * Deterministic chunk → region assignment (spatial sharding — critical-path item 3).
     *
     * <p>A pure function of chunk coordinates: every block in a chunk maps to exactly one
     * region, so a chunk is never split across regions ("chunk ownership"). This is the
     * spatial replacement for {@code entityId % numRegions} identity sharding — entities are
     * grouped by <em>where they are</em>, not by an arbitrary id, which is the precondition
     * for region-owned chunk storage and dynamic split/merge.
     *
     * <p>The mapping is a fibonacci-style hash stripe over the packed chunk key, reduced mod
     * {@code numRegions}. It is deterministic on a fixed {@code numRegions}. Note the
     * determinism contract holds for <em>any</em> partition (§1.6 — boundaries change
     * scheduling, never results), so the hash-flatness gates pass regardless of this function;
     * spatial <em>locality</em> (a region owning a contiguous block of chunks, to minimise
     * cross-region messaging) is a later tuning of this mapping, not a correctness concern.
     */
    public int regionForChunk(int chunkX, int chunkZ) {
        return ownership.owner(chunkX, chunkZ);
    }

    private int regionForBlock(int blockX, int blockZ) {
        return regionForChunk(Math.floorDiv(blockX, 16), Math.floorDiv(blockZ, 16));
    }

    /**
     * Re-partition all entities by the chunk their {@link Position} occupies, via
     * {@link #regionForChunk}. The spatial counterpart to the {@code entityId % numRegions}
     * initial assignment: call between ticks (after {@link #applyToMC}, before the next
     * {@link #syncFromMC}) so each entity lives in the region that owns its current chunk.
     * Component data migrates with the entity through {@link #repartitionByPosition}, so the
     * seed-once "ECS owns the value afterwards" invariant is preserved across the move.
     *
     * <p>Chunk coords derive from block coords as {@code floor(pos) >> 4}, matching MC's
     * {@code SectionPos.blockToSectionCoord(Mth.floor(x))} — computed MC-free here.
     */
    public void repartitionBySpatialChunk() {
        if (CHECK_OWNERSHIP) checkOwnership();
        repartitionByPosition(pos -> (long) regionForChunk(
            Math.floorDiv((int) Math.floor(pos.x()), 16),
            Math.floorDiv((int) Math.floor(pos.z()), 16)));
        if (CHECK_OWNERSHIP) {
            lastChunkOf.clear();
            for (int i = 0; i < numRegions; i++) {
                for (long eid : stores[i].entityIds()) {
                    Position p = stores[i].get(eid, Position.class);
                    if (p != null) lastChunkOf.put(eid, chunkKeyOf(p));
                }
            }
        }
    }

    /**
     * {@code -Dlattice.checkOwnership} (§1.6 oracle): an entity that has not changed chunk since
     * the last repartition must already live in its chunk's owner region. Region membership is
     * derived from chunk ownership, never decided per entity — so a topology op that moved
     * entities without moving their chunks throws here; {@link #checkChunkState} covers the
     * chunks' queued state.
     */
    private void checkOwnership() {
        checkChunkState();
        for (int i = 0; i < numRegions; i++) {
            for (long eid : stores[i].entityIds()) {
                Position p = stores[i].get(eid, Position.class);
                if (p == null) continue;
                long key = chunkKeyOf(p);
                Long last = lastChunkOf.get(eid);
                int owner = regionForChunk((int) (key >> 32), (int) key);
                if (last != null && last == key && owner != i) {
                    throw new IllegalStateException("[Lattice] ownership violated: entity " + eid
                        + " in region " + i + " but its unchanged chunk (" + (int) (key >> 32) + ","
                        + (int) key + ") is owned by region " + owner);
                }
            }
        }
    }

    /**
     * {@code -Dlattice.checkOwnership}: every queued per-chunk entry (falls, fluid and block
     * ticks, their keys, block events) sits in the bucket of its chunk's owner. Queues drain
     * globally, so a misfiled entry is invisible to hashes — this asserts it directly.
     */
    private void checkChunkState() {
        checkBuckets("pendingFalls", pendingFalls, f -> regionForBlock(f.x, f.z));
        checkBuckets("resolvedFalls", resolvedFalls, f -> regionForBlock(f.x(), f.z()));
        checkBuckets("pendingFluids", pendingFluids, t -> regionForBlock(t.x(), t.z()));
        checkBuckets("pendingBlockTicks", pendingBlockTicks, t -> regionForBlock(t.x(), t.z()));
        checkBuckets("pendingFluidKeys", pendingFluidKeys, k -> regionForBlock(k.x(), k.z()));
        checkBuckets("pendingBlockTickKeys", pendingBlockTickKeys, k -> regionForBlock(k.x(), k.z()));
        checkBuckets("pendingBlockEventKeys", pendingBlockEventKeys, k -> regionForBlock(k.x(), k.z()));
        checkBuckets("pendingBlockEvents", pendingBlockEvents, e -> regionForBlock(e.key().x(), e.key().z()));
    }

    private static <T, C extends java.util.Collection<T>> void checkBuckets(String what, C[] buckets,
                                                                           java.util.function.ToIntFunction<T> owner) {
        for (int i = 0; i < buckets.length; i++) {
            for (T t : buckets[i]) {
                int o = owner.applyAsInt(t);
                if (o != i) {
                    throw new IllegalStateException("[Lattice] ownership violated: " + what + " entry " + t
                        + " in region " + i + " but its chunk is owned by region " + o);
                }
            }
        }
    }

    private static long chunkKeyOf(Position p) {
        int cx = Math.floorDiv((int) Math.floor(p.x()), 16), cz = Math.floorDiv((int) Math.floor(p.z()), 16);
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    private static final boolean CHECK_OWNERSHIP = System.getProperty("lattice.checkOwnership") != null;
    private final Map<Long, Long> lastChunkOf = new HashMap<>();

    /**
     * Stage explosion blast damage for a carved {@link net.minecraft.world.entity.item.ItemEntity}
     * this tick (§2.8). Called from the vanilla {@code ServerExplosion} patch on the
     * GlobalTickThread, inside {@code vanillaTick.run()}, before {@code coordinator.tick()}.
     *
     * <p>Accumulates damage additively (multiple overlapping explosions per tick each call
     * {@code hurtServer} independently in vanilla — this mirrors that behaviour).
     * {@link #syncFromMC} resets {@link BombDamage} to 0 each tick so stale values
     * never carry over.
     *
     * <p><b>Thread safety:</b> only call from the GlobalTickThread. No synchronisation.
     */
    public static void stageBombDamage(long entityId, int amount) {
        LatticeServer inst = INSTANCE;
        if (!HEALTH_CARVED || inst == null) return;
        int ri = inst.regionFor(entityId);
        BombDamage prev = inst.stores[ri].get(entityId, BombDamage.class);
        inst.stores[ri].set(entityId, new BombDamage(prev != null ? prev.amount() + amount : amount));
    }

    /**
     * Stage a Lattice-owned falling-block scheduled tick (§2.5 sub-track D). Called from the
     * {@code FallingBlock} patch's {@code onPlace}/{@code updateShape} in place of vanilla's own
     * {@code scheduleTick} — vanilla's {@code LevelTicks} never learns about this position, so
     * this queue is the sole driver of when it fires.
     *
     * <p>Routes to the region owning the position's chunk via {@link #regionForChunk}, exactly
     * like block writes (§2.1) — block-position state is region-owned by chunk, not by an
     * entity id.
     *
     * <p><b>Thread safety:</b> only call from the GlobalTickThread, before {@code coordinator.tick()}
     * — mirrors {@link #stageBombDamage}.
     *
     * @param sourceStateId opaque block-state ID of the block being scheduled to fall (the state
     *                      passed to vanilla's {@code onPlace}/{@code updateShape})
     * @param delay         ticks until due, exactly as vanilla's {@code getDelayAfterPlace()}
     */
    public static void stageFallingBlockSchedule(int blockX, int blockY, int blockZ, int sourceStateId, int delay) {
        LatticeServer inst = INSTANCE;
        if (!FALLING_BLOCK_CARVED || inst == null) return;
        int ri = inst.regionForChunk(Math.floorDiv(blockX, 16), Math.floorDiv(blockZ, 16));
        // Dedup by position, mirroring vanilla LevelChunkTicks.schedule (ticksPerPosition, a
        // Set keyed on ScheduledTick.UNIQUE_TICK_HASH = type+pos): a second scheduleTick for a
        // position already pending is a silent no-op — the original's trigger time wins.
        // Without this, onPlace (on placement) and updateShape (on a subsequent neighbor
        // change, e.g. a block placed on top) can both schedule the same position, staging two
        // PendingFall entries that would both resolve on the same tick.
        for (PendingFall existing : inst.pendingFalls[ri]) {
            if (existing.x == blockX && existing.y == blockY && existing.z == blockZ) return;
        }
        // Session 61: also dedup against this tick's already-resolved-but-not-yet-cleared falls.
        // applyFallingBlockFalls (host, GlobalTickThread) calls the real FallingBlockEntity.fall
        // for each resolved position in turn; that call's own level.setBlock(..., flag=3) fires
        // vanilla's still-live neighbor-update propagation, which can call back into this same
        // patch hook for a position that this same tick's FallingBlockFxSystem fixpoint already
        // resolved but whose real Level mutation (and thus visible removal) hasn't happened yet
        // (it's still earlier/later in the same applyFallingBlockFalls loop). Without this guard,
        // that stale re-trigger stages a phantom duplicate fall for a position already becoming a
        // FallingBlockEntity — confirmed via the two-stacked-blocks cascade probe (session 61).
        for (ResolvedFall already : inst.resolvedFalls[ri]) {
            if (already.x() == blockX && already.y() == blockY && already.z() == blockZ) return;
        }
        inst.pendingFalls[ri].add(new PendingFall(blockX, blockY, blockZ, sourceStateId, delay, inst.nextFallSeq++));
    }

    /**
     * Stage a Lattice-owned water scheduled tick (§2.5 sub-track D, fluids). Called from the
     * {@code ServerLevel.fluidTicks.schedule} patch in place of vanilla's own registration.
     *
     * <p>Routes to the region owning the position's chunk ({@link #regionForChunk}). Dedups on
     * {@code (pos, fluidType)} exactly like vanilla's {@code LevelChunkTicks.ticksPerPosition}:
     * a second schedule for a still-pending {@code (pos, type)} is a silent no-op and the
     * original's trigger time and order win. An entry stops being "pending" the moment the
     * resolver collects it as due — again matching vanilla, whose {@code poll()} removes it from
     * {@code ticksPerPosition} before it runs — so a tick may re-schedule its own position.
     *
     * <p><b>Thread safety:</b> GlobalTickThread only.
     */
    public static void stageFluidSchedule(int x, int y, int z, int fluidTypeId, long triggerTick,
                                          int priority, long seq) {
        LatticeServer inst = INSTANCE;
        if (!FLUID_CARVED || inst == null) return;
        int ri = inst.regionForChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        if (inst.pendingFluidKeys[ri].add(new TickKey(x, y, z, fluidTypeId))) {
            inst.pendingFluids[ri].add(new PendingTick(x, y, z, fluidTypeId, triggerTick, priority, seq));
        }
    }

    /** Lattice-side answer to {@code LevelTicks.hasScheduledTick} for carved water ticks. */
    public static boolean hasPendingFluidTick(int x, int y, int z, int fluidTypeId) {
        LatticeServer inst = INSTANCE;
        if (!FLUID_CARVED || inst == null) return false;
        int ri = inst.regionForChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        return inst.pendingFluidKeys[ri].contains(new TickKey(x, y, z, fluidTypeId));
    }

    /** {@code LevelTicks.schedule} for a block tick under {@link #BLOCK_TICKS_CARVED}. */
    public static void stageBlockSchedule(int x, int y, int z, int blockTypeId, long triggerTick,
                                          int priority, long seq) {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_TICKS_CARVED || inst == null) return;
        int ri = inst.regionForChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        if (inst.pendingBlockTickKeys[ri].add(new TickKey(x, y, z, blockTypeId))) {
            inst.pendingBlockTicks[ri].add(new PendingTick(x, y, z, blockTypeId, triggerTick, priority, seq));
        }
    }

    /** {@code LevelTicks.hasScheduledTick}: queued and not yet drained. */
    public static boolean hasPendingBlockTick(int x, int y, int z, int blockTypeId) {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_TICKS_CARVED || inst == null) return false;
        int ri = inst.regionForChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        return inst.pendingBlockTickKeys[ri].contains(new TickKey(x, y, z, blockTypeId));
    }

    /** {@code LevelTicks.willTickThisTick}: drained this tick, not yet run. */
    public static boolean willBlockTickThisTick(int x, int y, int z, int blockTypeId) {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_TICKS_CARVED || inst == null) return false;
        return inst.blockTicksToRun.contains(new TickKey(x, y, z, blockTypeId));
    }

    /** {@code ServerLevel.blockEvent} under {@link #BLOCK_EVENTS_CARVED}. */
    public static void stageBlockEvent(int x, int y, int z, int blockId, int a, int b) {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_EVENTS_CARVED || inst == null) return;
        int ri = inst.regionForChunk(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
        BlockEventKey key = new BlockEventKey(x, y, z, blockId, a, b);
        if (Boolean.getBoolean("lattice.blockEventsLog")) System.out.println("[Lattice] blockEvent staged " + key + " region=" + ri);
        if (inst.pendingBlockEventKeys[ri].add(key)) {
            inst.pendingBlockEvents[ri].add(new PendingBlockEvent(key, inst.blockEventSeq++));
        }
    }

    /**
     * Remove and return the oldest queued block event across all regions as
     * {@code {x, y, z, blockId, paramA, paramB}}, or null when none are left — vanilla's
     * {@code blockEvents.removeFirst()}. Each region FIFO is already in seq order, so the global
     * oldest is the smallest head.
     */
    public static int[] pollBlockEvent() {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_EVENTS_CARVED || inst == null) return null;
        int best = -1;
        for (int i = 0; i < inst.numRegions; i++) {
            PendingBlockEvent head = inst.pendingBlockEvents[i].peekFirst();
            if (head != null && (best < 0 || head.seq() < inst.pendingBlockEvents[best].peekFirst().seq())) best = i;
        }
        if (best < 0) return null;
        BlockEventKey k = inst.pendingBlockEvents[best].pollFirst().key();
        inst.pendingBlockEventKeys[best].remove(k);
        // Negative control (lattice.blockEventsDrop): discard every event — the oracle must FAIL.
        if (Boolean.getBoolean("lattice.blockEventsLog")) System.out.println("[Lattice] blockEvent polled " + k + (BLOCK_EVENTS_DROP ? " DROPPED" : ""));
        if (BLOCK_EVENTS_DROP) return pollBlockEvent();
        return new int[] {k.x(), k.y(), k.z(), k.blockId(), k.a(), k.b()};
    }

    /** {@code ServerLevel.clearBlockEvents(BoundingBox)}: drop queued events inside the box. */
    public static void clearBlockEvents(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_EVENTS_CARVED || inst == null) return;
        for (int i = 0; i < inst.numRegions; i++) {
            Set<BlockEventKey> keys = inst.pendingBlockEventKeys[i];
            inst.pendingBlockEvents[i].removeIf(e -> {
                BlockEventKey k = e.key();
                boolean inside = k.x() >= minX && k.x() <= maxX && k.y() >= minY && k.y() <= maxY
                    && k.z() >= minZ && k.z() <= maxZ;
                if (inside) keys.remove(k);
                return inside;
            });
        }
    }

    /** Runs one drained block tick through vanilla's own {@code ServerLevel.tickBlock}. */
    @FunctionalInterface
    public interface BlockTickRunner {
        void tickBlock(int x, int y, int z, int blockTypeId);
    }

    /**
     * Drain and run this tick's Lattice-owned block ticks (§2.5): called by the
     * {@code ServerLevel.tick} patch right after vanilla's {@code blockTicks.tick} (which no
     * longer holds any), on the GlobalTickThread. Same collect-then-run semantics as
     * {@code LevelTicks.tick}: everything due is drained first (in
     * {@code (triggerTick, priority, subTickOrder)} order, capped at 65536), so ticks scheduled
     * while running wait for a later tick, and {@link #willBlockTickThisTick} sees exactly the
     * drained-but-not-yet-run set.
     */
    public static void runBlockTicks(long gameTime, FluidTickResolver.ChunkTickable tickable,
                                     BlockTickRunner runner) {
        LatticeServer inst = INSTANCE;
        if (!BLOCK_TICKS_CARVED || inst == null) return;
        List<PendingTick> due = FluidTickResolver.drainDue(inst.pendingBlockTicks, gameTime, tickable,
            FluidTickResolver.MAX_TICKS);
        if (due.isEmpty()) return;
        for (PendingTick p : due) {
            TickKey k = new TickKey(p.x(), p.y(), p.z(), p.typeId());
            inst.pendingBlockTickKeys[inst.regionForChunk(Math.floorDiv(p.x(), 16), Math.floorDiv(p.z(), 16))].remove(k);
            inst.blockTicksToRun.add(k);
        }
        System.out.println("[Lattice] blockTicks gameTime=" + gameTime + " due=" + due.size()
            + (BLOCK_TICKS_DROP ? " DROPPED" : ""));
        try {
            for (PendingTick p : due) {
                inst.blockTicksToRun.remove(new TickKey(p.x(), p.y(), p.z(), p.typeId()));
                if (!BLOCK_TICKS_DROP) runner.tickBlock(p.x(), p.y(), p.z(), p.typeId());
            }
        } finally {
            inst.blockTicksToRun.clear();
        }
    }

    /**
     * The patch-only half of the water carve. {@code src/} compiles against unpatched vanilla,
     * where these are private or protected; the {@code ServerLevel} patch implements this with
     * the {@code FlowingFluid} accessors it adds.
     */
    public interface FluidHost {
        /** {@code FlowingFluid.canHoldAnyFluid} (private static in vanilla). */
        boolean canHoldAnyFluid(net.minecraft.world.level.block.state.BlockState state);
        int waterTickDelay();
        int waterDropOff();
        int waterSlopeFindDistance();
        /** {@code WaterFluid.canConvertToSource} — the {@code WATER_SOURCE_CONVERSION} game rule. */
        boolean waterCanConvertToSource();
        /** Vanilla's own {@code ServerLevel.tickFluid} — the fallback. */
        void tickFluid(net.minecraft.core.BlockPos pos, net.minecraft.world.level.material.Fluid type);
        /**
         * {@code FlowingFluid.spreadTo(level, pos, level.getBlockState(pos), direction, target)}
         * on {@code ticking}.
         */
        void spreadTo(net.minecraft.core.BlockPos pos, net.minecraft.core.Direction direction,
                      net.minecraft.world.level.material.FluidState target,
                      net.minecraft.world.level.material.Fluid ticking);
    }

    /**
     * Run this tick's Lattice-owned water ticks (§2.5 sub-track D, fluids). Called by the
     * {@code ServerLevel.tick} patch at vanilla's own fluid-drain point, right after
     * {@code fluidTicks.tick} (which no longer holds any water), overworld only, on the
     * GlobalTickThread.
     *
     * <p>Compute: {@link FluidTickResolver} resolves every due tick against the region
     * snapshots, routed by {@link #regionForChunk}. Commit: each resolved tick's read set is
     * checked against the live level first; if it matches, its ops are applied through the real
     * vanilla calls (so neighbour updates and the re-entrant schedules they trigger happen in
     * vanilla order); if not — or if the resolver could not model the tick — vanilla's own
     * {@code tickFluid} runs it, and every later tick of that component too. Snapshots are then
     * brought up to date from the level at every position the tick could have written.
     *
     * @param tickable         vanilla's chunk-level tick predicate
     * @param visibleChunkKeys every FULL chunk; any not yet captured is captured first, so the
     *                         snapshots cover every chunk a due tick could read
     */
    public static void resolveFluidTicks(Level level, long gameTime, FluidTickResolver.ChunkTickable tickable,
                                         long[] visibleChunkKeys, FluidHost host) {
        LatticeServer inst = INSTANCE;
        if (!FLUID_CARVED || inst == null) return;
        inst.resolveFluidTicksImpl(level, gameTime, tickable, visibleChunkKeys, host);
    }

    private void resolveFluidTicksImpl(Level level, long gameTime, FluidTickResolver.ChunkTickable tickable,
                                       long[] visibleChunkKeys, FluidHost host) {
        if (fluidProps == null) {
            fluidProps = LatticeFluidProps.build(host::canHoldAnyFluid, host.waterTickDelay(),
                host.waterDropOff(), host.waterSlopeFindDistance());
        }
        for (long key : visibleChunkKeys) {
            int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
            RegionBlockSnapshot snap = blockSnapshots[regionForChunk(cx, cz)];
            if (!snap.hasChunk(cx, cz)) snap.capture(level, Set.of(key));
        }

        List<PendingTick> due = FluidTickResolver.drainDue(pendingFluids, gameTime, tickable,
            FluidTickResolver.MAX_TICKS);
        if (due.isEmpty()) return;
        for (PendingTick p : due) {
            pendingFluidKeys[regionForChunk(Math.floorDiv(p.x(), 16), Math.floorDiv(p.z(), 16))]
                .remove(new TickKey(p.x(), p.y(), p.z(), p.typeId()));
        }

        int minY = level.getMinY(), maxY = level.getMaxY();
        FluidBlockView view = (x, y, z) -> {
            if (y < minY || y > maxY) return FluidBlockView.UNCAPTURED;
            int cx = Math.floorDiv(x, 16), cz = Math.floorDiv(z, 16);
            RegionBlockSnapshot snap = blockSnapshots[regionForChunk(cx, cz)];
            return snap.hasChunk(cx, cz) ? snap.blockStateId(x, y, z) : FluidBlockView.UNCAPTURED;
        };
        FluidTickResolver.Result r = FluidTickResolver.resolve(due, view, fluidProps,
            host.waterCanConvertToSource(), FLUID_FORCE_FALLBACK, false);

        boolean[] desynced = new boolean[r.components()];
        int applied = 0, fallback = 0, desync = 0;
        String firstDesync = null;
        net.minecraft.core.BlockPos.MutableBlockPos m = new net.minecraft.core.BlockPos.MutableBlockPos();
        for (FluidTickResolver.ResolvedTick t : r.ticks()) {
            PendingTick e = t.entry();
            if (t.modelled() && !desynced[t.component()]) {
                int[] reads = t.reads();
                int bad = -1;
                for (int i = 0; i < reads.length && bad < 0; i += 4) {
                    m.set(reads[i], reads[i + 1], reads[i + 2]);
                    if (net.minecraft.world.level.block.Block.getId(level.getBlockState(m)) != reads[i + 3]) bad = i;
                }
                if (bad < 0) {
                    for (FluidOp op : t.ops()) applyFluidOp(level, op, host);
                    for (FluidOp op : t.ops()) {
                        if (op.kind() == FluidOp.SET || op.kind() == FluidOp.SPREAD) {
                            mirrorBlockToSnapshots(level, op.x(), op.y(), op.z());
                        }
                    }
                    applied++;
                    continue;
                }
                desynced[t.component()] = true;
                desync++;
                if (firstDesync == null) {
                    firstDesync = reads[bad] + "," + reads[bad + 1] + "," + reads[bad + 2]
                        + " assumed " + reads[bad + 3];
                }
                // Self-heal: whatever made the snapshot stale, re-read everything this tick read.
                for (int i = 0; i < reads.length; i += 4) {
                    mirrorBlockToSnapshots(level, reads[i], reads[i + 1], reads[i + 2]);
                }
            }
            host.tickFluid(new net.minecraft.core.BlockPos(e.x(), e.y(), e.z()),
                BuiltInRegistries.FLUID.byId(e.typeId()));
            fallback++;
            // Vanilla's water tick writes at most the position, below it and its four sides.
            mirrorBlockToSnapshots(level, e.x(), e.y(), e.z());
            mirrorBlockToSnapshots(level, e.x(), e.y() - 1, e.z());
            mirrorBlockToSnapshots(level, e.x(), e.y(), e.z() - 1);
            mirrorBlockToSnapshots(level, e.x(), e.y(), e.z() + 1);
            mirrorBlockToSnapshots(level, e.x() - 1, e.y(), e.z());
            mirrorBlockToSnapshots(level, e.x() + 1, e.y(), e.z());
        }

        int[] queued = new int[numRegions];
        for (int i = 0; i < numRegions; i++) queued[i] = pendingFluids[i].size();
        System.out.println("[Lattice] fluid gameTime=" + gameTime + " due=" + due.size()
            + " applied=" + applied + " fallback=" + fallback + " desync=" + desync
            + " components=" + r.components() + " queued=" + Arrays.toString(queued)
            + (r.firstBail() != null ? " bail=" + r.firstBail() : "")
            + (firstDesync != null ? " firstDesync=" + firstDesync : ""));
        if (FLUID_STRICT && fallback > 0) {
            throw new IllegalStateException("[Lattice] fluidStrict: " + fallback + " of " + due.size()
                + " water ticks fell back to vanilla at gameTime=" + gameTime
                + " (bail=" + r.firstBail() + ", firstDesync=" + firstDesync + ")");
        }
    }

    private static void applyFluidOp(Level level, FluidOp op, FluidHost host) {
        net.minecraft.core.BlockPos pos = new net.minecraft.core.BlockPos(op.x(), op.y(), op.z());
        switch (op.kind()) {
            case FluidOp.SET -> level.setBlock(pos,
                net.minecraft.world.level.block.Block.stateById(op.stateId()), 3);
            case FluidOp.SCHEDULE -> level.scheduleTick(pos,
                BuiltInRegistries.FLUID.byId(op.fluidTypeId()), op.delay());
            case FluidOp.SPREAD -> host.spreadTo(pos, net.minecraft.core.Direction.from3DDataValue(op.direction()),
                net.minecraft.world.level.block.Block.stateById(op.stateId()).getFluidState(),
                BuiltInRegistries.FLUID.byId(op.fluidTypeId()));
            default -> throw new IllegalStateException("unexpected fluid op " + op);
        }
    }

    /**
     * Copy the level's block at a position into every region snapshot that has captured its
     * chunk (a snapshot that has not is left alone: a write would create an all-air section
     * that its later capture would then refuse to replace).
     */
    private void mirrorBlockToSnapshots(Level level, int x, int y, int z) {
        if (y < level.getMinY() || y > level.getMaxY()) return;
        int cx = Math.floorDiv(x, 16), cz = Math.floorDiv(z, 16);
        int id = net.minecraft.world.level.block.Block.getId(
            level.getBlockState(new net.minecraft.core.BlockPos(x, y, z)));
        for (RegionBlockSnapshot snap : blockSnapshots) {
            if (snap.hasChunk(cx, cz) && snap.blockStateId(x, y, z) != id) snap.applyBlockWrite(x, y, z, id);
        }
    }

    /**
     * Set the world seed for all region schedulers (§1.4).
     * Call before the first tick.
     */
    public void setWorldSeed(long seed) {
        for (PhaseScheduler s : schedulers) s.setWorldSeed(seed);
    }

    /** Set coordinator parallelism (axis A — regions in parallel). */
    public void setCoordinatorParallelism(int cores) {
        coordinator.setParallelism(cores);
    }

    /** Set per-region scheduler parallelism (axis B — entity-range fan-out). */
    public void setSchedulerParallelism(int cores) {
        for (PhaseScheduler s : schedulers) s.setParallelism(cores);
        schedulerCores = cores;
    }

    @Override
    public void close() {
        coordinator.close();
        INSTANCE = null;
    }

    // ── Accessors ─────────────────────────────────────────────────────────────

    /** Region 0's store (backward-compatible single-region accessor). */
    public ComponentStore store() { return stores[0]; }

    /** Region {@code i}'s store. */
    public ComponentStore store(int i) { return stores[i]; }

    /** Region 0's scheduler (backward-compatible single-region accessor). */
    public PhaseScheduler scheduler() { return schedulers[0]; }

    /** Region {@code i}'s scheduler. */
    public PhaseScheduler scheduler(int i) { return schedulers[i]; }

    /** Number of regions configured at construction. */
    public int numRegions() { return numRegions; }

    /**
     * Primitive sync — routes entity data to the correct region store.
     * Extracted from {@link #syncFromMC} so tests can drive the routing path
     * without requiring real MC {@code Entity} instances.
     *
     * <p>Always seeds/updates Position and Velocity, even for entities already in the store.
     * Use for initial spawn, repartition, and test routing. The §2.3 authority flip (seed-once
     * for existing entities) lives in the {@link #syncFromMC} path; see
     * {@link #seedPositionOnce} and {@link #seedVelocityOnce}.
     *
     * <p>Package-private for unit tests; called by {@link #syncFromMC}.
     */
    void syncEntity(long id, double x, double y, double z, double dx, double dy, double dz) {
        stores[regionFor(id)].spawn(id, new Position(x, y, z), new Velocity(dx, dy, dz));
    }

    /**
     * §2 sub-track C: entity lifecycle reconciliation. MC's live entity list is the source of
     * truth for "does this entity still exist" — any store entry whose id is not in
     * {@code liveIds} was removed by some MC-side mechanic Lattice does not model (player
     * pickup, fire death, projectile impact, ...). Without this, a removed entity's components
     * (Position, ItemKey, StackCount, ...) linger forever in the owning region's store and keep
     * participating in systems that scan a region's full store rather than just the MC-present
     * subset (e.g. {@link io.github.mainulf.lattice.ecs.MergeSystem#resolve}), corrupting
     * outcomes for entities that are still genuinely alive.
     *
     * <p>Package-private for unit tests; called by {@link #syncFromMC}.
     */
    void reconcileEntityLifecycle(Set<Long> liveIds) {
        for (int i = 0; i < numRegions; i++) {
            for (long id : stores[i].entityIds()) {
                if (!liveIds.contains(id) && !mirroredIds.contains(id)) stores[i].kill(id);
            }
        }
    }

    /**
     * §2.3 seed-once for Position and Velocity — called from {@link #syncFromMC} when
     * {@link #MOVEMENT_CARVED} is set. Once an entity is in the store, ECS owns Position
     * and Velocity; this call is a no-op for existing entities.
     *
     * <p>Package-private so the oracle test can exercise the guarded path without a real MC
     * entity.
     */
    void seedPositionOnce(long id, double x, double y, double z) {
        int ri = regionFor(id);
        if (!stores[ri].has(id, Position.class)) {
            stores[ri].set(id, new Position(x, y, z));
        }
    }

    /**
     * §2.3 seed-once for Velocity — called from {@link #syncFromMC} when
     * {@link #MOVEMENT_CARVED} is set. Parallel to {@link #seedPositionOnce}.
     *
     * <p>Package-private for the oracle test.
     */
    void seedVelocityOnce(long id, double dx, double dy, double dz) {
        int ri = regionFor(id);
        if (!stores[ri].has(id, Velocity.class)) {
            stores[ri].set(id, new Velocity(dx, dy, dz));
        }
    }

    /** Package-private test accessor — returns the current routing-region index for an entity. */
    int regionIndexFor(long entityId) { return regionFor(entityId); }

    // ── Internal ──────────────────────────────────────────────────────────────

    /**
     * Seed the {@link Age} component from the MC entity's current age field, but only on
     * the first sync (when {@code Age} is not yet in the store). After the first tick
     * {@link LifetimeSystem} owns age; re-reading MC would reset the ECS counter because
     * the vanilla age field is frozen (ItemEntity.tick() skips the increment when
     * {@link #AGE_CARVED} is set).
     */
    /**
     * Sync {@link FluidStatus} from the current MC entity state. Updated every tick
     * because entities can move in/out of fluid between ticks.
     * Only called when {@link #MOVEMENT_CARVED} is set (fluid physics is part of movement).
     */
    private void syncFluidStatus(Entity e) {
        int ri = regionFor(e.getId());
        int kind;
        if (e.isInWater() && e.getFluidHeight(FluidTags.WATER) > 0.1F) {
            kind = FluidStatus.WATER;
        } else if (e.isInLava() && e.getFluidHeight(FluidTags.LAVA) > 0.1F) {
            kind = FluidStatus.LAVA;
        } else {
            kind = FluidStatus.NONE;
        }
        stores[ri].set(e.getId(), new FluidStatus(kind));
    }

    /**
     * Sync {@link CactusContact} from the block snapshot (§2.9). Mirrors vanilla
     * {@code Entity.checkInsideBlocks}: {@code entityInside} fires for every block position
     * the entity's AABB (deflated by 1e-5) intersects, and {@code CactusBlock} does not
     * override {@code getEntityInsideCollisionShape} (default {@code Shapes.block()}), so
     * plain block-pos intersection is the contact test. A floor(pos) check alone would be
     * wrong twice over: an item standing <i>beside</i> a cactus pokes its box into the cactus
     * block (the cactus shape is inset 1px from the block bounds) and takes damage in vanilla,
     * while an item <i>overlapping</i> the cactus collision shape gets {@code noPhysics=true}
     * and takes no block effects at all ({@code Entity.isAffectedByBlocks}).
     * Called after {@link #seedHealthOnce} (which seeds {@code CactusContact(false)}) so the
     * reset-then-override ordering is correct. Only called when {@link #HEALTH_CARVED}.
     */
    private void syncCactusContact(Entity e) {
        if (!HEALTH_CARVED) return;
        if (!(e instanceof ItemEntity)) return;
        int ri = regionFor(e.getId());
        net.minecraft.world.phys.AABB bb = e.getBoundingBox().deflate(1.0E-5F);
        int x0 = Mth.floor(bb.minX), x1 = Mth.floor(bb.maxX);
        int y0 = Mth.floor(bb.minY), y1 = Mth.floor(bb.maxY);
        int z0 = Mth.floor(bb.minZ), z1 = Mth.floor(bb.maxZ);
        for (int by = y0; by <= y1; by++) {
            for (int bx = x0; bx <= x1; bx++) {
                for (int bz = z0; bz <= z1; bz++) {
                    if (blockSnapshots[ri].getBlockState(bx, by, bz)
                            .is(net.minecraft.world.level.block.Blocks.CACTUS)) {
                        stores[ri].set(e.getId(), new CactusContact(true));
                        return;
                    }
                }
            }
        }
    }

    /**
     * Seed {@link PickupDelay} from the MC entity's private {@code pickupDelay} field,
     * but only on the first sync (when {@code PickupDelay} is not yet in the store).
     * After the first tick {@link PickupDelaySystem} owns the countdown.
     *
     * <p>Uses reflection because {@code ItemEntity.pickupDelay} is private and the vanilla
     * jar has no getter. Cached via {@link #PICKUP_DELAY_FIELD}.
     */
    private void seedPickupDelayOnce(Entity e) {
        if (!PICKUP_CARVED) return;
        if (!(e instanceof ItemEntity)) return;
        int ri = regionFor(e.getId());
        if (!stores[ri].has(e.getId(), PickupDelay.class)) {
            try {
                int delay = PICKUP_DELAY_FIELD.getInt(e);
                stores[ri].set(e.getId(), new PickupDelay(delay));
            } catch (IllegalAccessException ex) {
                throw new RuntimeException("Cannot read ItemEntity.pickupDelay", ex);
            }
        }
    }

    private static final java.lang.reflect.Field PICKUP_DELAY_FIELD;
    static {
        try {
            PICKUP_DELAY_FIELD = ItemEntity.class.getDeclaredField("pickupDelay");
            PICKUP_DELAY_FIELD.setAccessible(true);
        } catch (NoSuchFieldException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    /**
     * Seed {@link ItemHealth} from the MC ItemEntity's private {@code health} field,
     * but only on the first sync. After the first tick {@link HealthSystem} owns it.
     * Also seeds {@link FluidStatus} and {@link BombDamage} for HealthSystem's declared-read
     * pre-filter requirement.
     */
    private void seedHealthOnce(Entity e) {
        if (!HEALTH_CARVED) return;
        if (!(e instanceof ItemEntity)) return;
        int ri = regionFor(e.getId());
        if (!stores[ri].has(e.getId(), ItemHealth.class)) {
            try {
                int hp = ITEM_HEALTH_FIELD.getInt(e);
                stores[ri].set(e.getId(), new ItemHealth(hp));
            } catch (IllegalAccessException ex) {
                throw new RuntimeException("Cannot read ItemEntity.health", ex);
            }
        }
        // HealthSystem declares FluidStatus as a read; ensure the component is present
        // so multi-core pre-filtering (ChunkedView) includes the entity.
        if (!stores[ri].has(e.getId(), FluidStatus.class)) {
            // FluidStatus is synced per-tick by syncFluidStatus when MOVEMENT_CARVED;
            // when only HEALTH_CARVED is set, seed a NONE default here (overwritten if fluid).
            stores[ri].set(e.getId(), new FluidStatus(FluidStatus.NONE));
        }
        // HealthSystem declares BombDamage as a read (§2.8 explosion damage). Reset to 0 every
        // tick so staged blast damage from the previous tick never carries over.
        stores[ri].set(e.getId(), new BombDamage(0));
        // HealthSystem declares CactusContact as a read (§2.9 cactus damage). Reset to false
        // every tick; syncCactusContact() overrides with true for entities inside a cactus block.
        stores[ri].set(e.getId(), new CactusContact(false));
    }

    private static final java.lang.reflect.Field ITEM_HEALTH_FIELD;
    static {
        try {
            ITEM_HEALTH_FIELD = ItemEntity.class.getDeclaredField("health");
            ITEM_HEALTH_FIELD.setAccessible(true);
        } catch (NoSuchFieldException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    /**
     * Seed {@link FireTicks} from the MC entity's current {@code remainingFireTicks} field,
     * but only on the first sync (when {@code FireTicks} is not yet in the store).
     * After the first tick {@link FireSystem} owns the countdown.
     */
    private void seedFireTicksOnce(Entity e) {
        if (!FIRE_CARVED) return;
        if (!(e instanceof ItemEntity)) return;
        int ri = regionFor(e.getId());
        if (!stores[ri].has(e.getId(), FireTicks.class)) {
            stores[ri].set(e.getId(), new FireTicks(e.getRemainingFireTicks()));
        }
    }

    /**
     * {@code ItemEntity.target} stays vanilla-owned — {@code GiveCommand} and
     * {@code AdvancementRewards} set it after {@code player.drop} has already added the entity —
     * so it is mirrored into {@link MergeTarget} on every sync, never seeded once.
     */
    private void mirrorMergeTarget(Entity e) {
        if (!MERGE_CARVED || !(e instanceof ItemTargetAccess t)) return;
        int ri = regionFor(e.getId());
        java.util.UUID u = t.latticeTarget();
        if (u != null) {
            stores[ri].set(e.getId(), new MergeTarget(u.getMostSignificantBits(), u.getLeastSignificantBits()));
        } else if (stores[ri].has(e.getId(), MergeTarget.class)) {
            stores[ri].remove(e.getId(), MergeTarget.class);
        }
    }

    /**
     * Seed {@link ItemKey}, {@link StackCount}, and {@link MaxStackSize} from the MC
     * {@code ItemStack}, but only on the first sync (when {@code StackCount} is not yet in the
     * store). After the first tick {@link MergeSystem} owns the stack count; re-reading MC would
     * clobber a same-tick merge result with the pre-merge MC value. {@link ItemKey} mirrors
     * {@code ItemStack.isSameItemSameComponents}: item registry id combined with a components
     * hash (§ honest scope — collision-tolerant, compared only within a single tick).
     */
    private void seedMergeComponentsOnce(Entity e) {
        if (!MERGE_CARVED) return;
        if (!(e instanceof ItemEntity item)) return;
        int ri = regionFor(e.getId());
        if (stores[ri].has(e.getId(), StackCount.class)) return;
        net.minecraft.world.item.ItemStack stack = item.getItem();
        long itemId = BuiltInRegistries.ITEM.getId(stack.getItem());
        long key = (itemId << 32) ^ (stack.getComponents().hashCode() & 0xFFFFFFFFL);
        stores[ri].set(e.getId(), new ItemKey(key));
        stores[ri].set(e.getId(), new StackCount(stack.getCount()));
        stores[ri].set(e.getId(), new MaxStackSize(stack.getMaxStackSize()));
        // tickCount=0, prevPos=spawn position — matches vanilla's Entity.tickCount starting at 0
        // and xo/yo/zo initialised to the spawn position (see MergeCadence javadoc).
        stores[ri].set(e.getId(), new MergeCadence(0, e.getX(), e.getY(), e.getZ()));
    }

    private void seedAgeOnce(Entity e) {
        if (!AGE_CARVED) return;
        if (!(e instanceof ItemEntity item)) return;
        int ri = regionFor(e.getId());
        if (!stores[ri].has(e.getId(), Age.class)) {
            stores[ri].set(e.getId(), new Age(item.getAge()));
        }
    }

    /**
     * Spatial mode: an entity Lattice has not seen yet joins the region that owns its chunk,
     * never {@code id % numRegions} — after a merge that could name a dissolved region, whose
     * systems would not run for it this tick.
     */
    private int routeNewSpatially(Entity e) {
        long id = e.getId();
        Integer known = entityRegionIndex.get(id);
        if (known != null) return known;
        int ri = regionForBlock(Mth.floor(e.getX()), Mth.floor(e.getZ()));
        entityRegionIndex.put(id, ri);
        return ri;
    }

    /**
     * Spatial split (§1.6): region 0 hands the upper half of its occupied chunks, in (x, z)
     * order, to region 1 — chunk ownership moves first, then exactly the entities standing in
     * those chunks follow, so {@link #repartitionBySpatialChunk} agrees with the split instead
     * of undoing it. A region standing in a single chunk cannot split; the policy retries.
     */
    private List<RegionCoordinator.SplitMergeDecision> spatialSplit(Map<Long, Long> counts) {
        Map<Long, Long> chunkOf = new HashMap<>();
        for (long eid : stores[0].entityIds()) {
            Position p = stores[0].get(eid, Position.class);
            if (p == null) continue;
            chunkOf.put(eid, ChunkOwnership.key(Math.floorDiv((int) Math.floor(p.x()), 16),
                Math.floorDiv((int) Math.floor(p.z()), 16)));
        }
        if (new HashSet<>(chunkOf.values()).size() < 2) return List.of();
        long pivot = ChunkOwnership.pivot(chunkOf.values());
        ownership.split(0, 1, pivot);
        int rehomed = rehomeChunkState();
        if (CHECK_OWNERSHIP) checkChunkState();
        Set<Long> moving = new HashSet<>();
        chunkOf.forEach((eid, key) -> {
            if (ownership.owner(ChunkOwnership.chunkX(key), ChunkOwnership.chunkZ(key)) == 1) moving.add(eid);
        });
        dynamicSplitFired = true;
        indexRebuildNeeded = true;
        System.out.println("[Lattice] density split/merge: SPLIT fired at tick=" + dynamicPolicyTick
            + " region0Count=" + counts.get(0L) + " spatial pivot=(" + ChunkOwnership.chunkX(pivot) + ","
            + ChunkOwnership.chunkZ(pivot) + ") moving=" + moving.size() + " rehomed=" + rehomed + " (threshold=" + SPLIT_HIGH_THRESHOLD + ")");
        return List.of(RegionCoordinator.SplitMergeDecision.split(0L, regions[1], moving::contains));
    }

    /**
     * After a chunk-ownership change, move every piece of per-region chunk state to the chunk's
     * new owner: scheduled block/fluid ticks and their dedup keys, block events (re-sorted by
     * their global seq, which is their drain order), falling-block queues (region order then
     * list order — the order they are applied in), and the owned block snapshot sections.
     * Lists are mutated in place: region systems hold references to them.
     */
    private int rehomeChunkState() {
        int moved = rebucket(pendingFalls, f -> regionForBlock(f.x, f.z))
            + rebucket(resolvedFalls, f -> regionForBlock(f.x(), f.z()))
            + rebucket(pendingFluids, t -> regionForBlock(t.x(), t.z()))
            + rebucket(pendingBlockTicks, t -> regionForBlock(t.x(), t.z()))
            + rebucket(pendingFluidKeys, k -> regionForBlock(k.x(), k.z()))
            + rebucket(pendingBlockTickKeys, k -> regionForBlock(k.x(), k.z()))
            + rebucket(pendingBlockEventKeys, k -> regionForBlock(k.x(), k.z()));
        List<PendingBlockEvent> events = new ArrayList<>();
        for (int i = 0; i < numRegions; i++) {
            for (PendingBlockEvent e : pendingBlockEvents[i]) {
                events.add(e);
                if (regionForBlock(e.key().x(), e.key().z()) != i) moved++;
            }
            pendingBlockEvents[i].clear();
        }
        events.sort(java.util.Comparator.comparingLong(PendingBlockEvent::seq));
        for (PendingBlockEvent e : events) pendingBlockEvents[regionForBlock(e.key().x(), e.key().z())].add(e);
        for (int i = 0; i < numRegions; i++) blockSnapshots[i].handOffChunks(this::regionForChunk, i, blockSnapshots);
        return moved;
    }

    /** Re-file every entry under its owner, keeping relative order; returns how many changed bucket. */
    private static <T, C extends java.util.Collection<T>> int rebucket(C[] buckets,
                                                                      java.util.function.ToIntFunction<T> owner) {
        List<T> all = new ArrayList<>();
        List<Integer> src = new ArrayList<>();
        for (int i = 0; i < buckets.length; i++) {
            for (T t : buckets[i]) { all.add(t); src.add(i); }
            buckets[i].clear();
        }
        int moved = 0;
        for (int k = 0; k < all.size(); k++) {
            int to = owner.applyAsInt(all.get(k));
            if (to != src.get(k)) moved++;
            buckets[to].add(all.get(k));
        }
        return moved;
    }

    private int regionFor(long entityId) {
        return entityRegionIndex.getOrDefault(entityId, defaultRegionFor(entityId));
    }

    private int defaultRegionFor(long entityId) {
        int r = (int)(entityId % numRegions);
        return r < 0 ? r + numRegions : r;
    }

    /**
     * Rebuild the entity→region routing index from the current contents of all fixed stores.
     * Called after a policy-driven split or merge so that {@link #syncFromMC} routes entities
     * to the correct store in the next tick.
     *
     * <p>Scans {@code stores[0..numRegions-1]}. After a merge the dissolved store is empty
     * (entities were killed during migration), so the scan correctly places all entities in
     * the surviving store. After a split the new store has the migrated entities; their entries
     * in the surviving store were killed, so the scan correctly separates them.
     */
    private void rebuildEntityRegionIndex() {
        entityRegionIndex.clear();
        for (int i = 0; i < numRegions; i++) {
            for (long eid : stores[i].entityIds()) {
                entityRegionIndex.put(eid, i);
            }
        }
    }
}
