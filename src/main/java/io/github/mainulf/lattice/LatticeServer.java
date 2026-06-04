package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.*;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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

    private final int numRegions;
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

    // §2.1 block snapshot: frozen copy of chunk section data captured on the global tick
    // thread before coordinator.tick(). Eliminates live Level reads inside the tick loop.
    private final RegionBlockSnapshot blockSnapshot = new RegionBlockSnapshot();

    /** Single-region constructor (Phase 0–4 backward-compatible). */
    public LatticeServer() { this(1); }

    /**
     * Multi-region constructor. Each region gets its own store + scheduler.
     * Entity assignment: {@code entityId % numRegions}.
     */
    public LatticeServer(int numRegions) {
        if (numRegions < 1) throw new IllegalArgumentException("numRegions must be >= 1, got " + numRegions);
        this.numRegions = numRegions;
        this.stores     = new ComponentStore[numRegions];
        this.schedulers = new PhaseScheduler[numRegions];
        this.regions    = new Region[numRegions];
        this.coordinator = new RegionCoordinator();

        for (int i = 0; i < numRegions; i++) {
            stores[i]     = new ComponentStore();
            schedulers[i] = new PhaseScheduler(stores[i]);
            regions[i]    = new Region(i, stores[i], schedulers[i]);
            coordinator.addRegion(regions[i]);
        }

        if (MOVEMENT_CARVED) {
            for (int i = 0; i < numRegions; i++) {
                schedulers[i].register("live-movement", new LiveMovementSystem(),
                    LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            }
        }
    }

    // ── Tick ─────────────────────────────────────────────────────────────────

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
        vanillaTick.run();   // global step — always on the calling thread
        coordinator.tick();  // regional ECS — possibly parallel (axis A)
    }

    // ── MC ↔ ECS sync ────────────────────────────────────────────────────────

    /**
     * Sync current MC entity positions/velocities into the ECS stores.
     * Each entity is routed to its owning region via {@code entityId % numRegions}.
     * Call BEFORE {@link #tick(Runnable)} so the MOVEMENT-phase snapshot sees fresh data.
     * Safe to call every tick — idempotent for existing entities.
     *
     * <p>When {@link #MOVEMENT_CARVED} is set, a {@link RegionBlockSnapshot} is captured
     * from the live {@code Level} on this (global tick) thread before any ECS systems run,
     * then {@link FloorY} and {@link BlockFriction} are read from that frozen copy.
     * This is the §2.1 block-snapshot cleanse: no live {@code Level} access inside the
     * ECS tick loop; the PalettedContainer copies inside the snapshot are the first real
     * Layer-2 block data owned by the engine.
     */
    public void syncFromMC(Iterable<? extends Entity> entities) {
        if (MOVEMENT_CARVED) {
            // First pass: collect entities + build chunk key set for snapshot capture.
            List<Entity> entityList = new ArrayList<>();
            Set<Long> chunkKeys = new HashSet<>();
            Level level = null;
            for (Entity e : entities) {
                entityList.add(e);
                if (level == null) level = e.level();
                chunkKeys.add(ChunkPos.pack(
                        SectionPos.blockToSectionCoord(Mth.floor(e.getX())),
                        SectionPos.blockToSectionCoord(Mth.floor(e.getZ()))));
            }
            // Capture frozen block snapshot on the global tick thread (§2.1).
            blockSnapshot.clear();
            if (level != null) blockSnapshot.capture(level, chunkKeys);

            // Second pass: sync positions/velocities + block components from snapshot.
            for (Entity e : entityList) {
                Vec3 v = e.getDeltaMovement();
                syncEntity(e.getId(), e.getX(), e.getY(), e.getZ(), v.x, v.y, v.z);
                int blockX = Mth.floor(e.getX());
                int blockZ = Mth.floor(e.getZ());
                int surfaceY = blockSnapshot.getHeight(blockX, blockZ);
                // Block below entity: matches getBlockPosBelowThatAffectsMyMovement()
                // (offset = 0.500001F, null-mainSupportingBlockPos path) for carved items.
                int belowY = Mth.floor(e.getY() - 0.500001F);
                BlockState stateBelow = blockSnapshot.getBlockState(blockX, belowY, blockZ);
                int ri = regionFor(e.getId());
                stores[ri].set(e.getId(), new FloorY((double) surfaceY));
                stores[ri].set(e.getId(), new BlockFriction(stateBelow.getBlock().getFriction()));
            }
        } else {
            for (Entity e : entities) {
                Vec3 v = e.getDeltaMovement();
                syncEntity(e.getId(), e.getX(), e.getY(), e.getZ(), v.x, v.y, v.z);
            }
        }
    }

    /**
     * Write ECS-computed positions and velocities back to MC entities.
     * Each entity is read from its owning region's store.
     * Call AFTER {@link #tick(Runnable)} so entities reflect the committed values.
     */
    public void applyToMC(Iterable<? extends Entity> entities) {
        for (Entity e : entities) {
            long id      = e.getId();
            int  ri      = regionFor(id);
            Position pos = stores[ri].get(id, Position.class);
            Velocity vel = stores[ri].get(id, Velocity.class);
            if (pos != null) e.setPos(pos.x(), pos.y(), pos.z());
            if (vel != null) e.setDeltaMovement(vel.dx(), vel.dy(), vel.dz());
        }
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
    }

    @Override
    public void close() {
        coordinator.close();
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
     * <p>Package-private for unit tests; called by {@link #syncFromMC}.
     */
    void syncEntity(long id, double x, double y, double z, double dx, double dy, double dz) {
        stores[regionFor(id)].spawn(id, new Position(x, y, z), new Velocity(dx, dy, dz));
    }

    /** Package-private test accessor — returns the current routing-region index for an entity. */
    int regionIndexFor(long entityId) { return regionFor(entityId); }

    // ── Internal ──────────────────────────────────────────────────────────────

    private int regionFor(long entityId) {
        return entityRegionIndex.getOrDefault(entityId, defaultRegionFor(entityId));
    }

    private int defaultRegionFor(long entityId) {
        int r = (int)(entityId % numRegions);
        return r < 0 ? r + numRegions : r;
    }
}
