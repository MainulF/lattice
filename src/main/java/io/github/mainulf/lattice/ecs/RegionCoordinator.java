package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.LongPredicate;

/**
 * Coordinates ticking of multiple {@link Region}s and routes cross-region messages.
 *
 * <h2>Per-tick protocol</h2>
 * <ol>
 *   <li><b>Tick all regions</b> — if {@code parallelism > 1}, regions run concurrently on
 *       the coordinator's own pool (axis A). Each region uses its own scheduler pool for
 *       intra-region entity-range splitting (axis B). The two axes compose independently.
 *   <li><b>Global barrier</b> — all regions complete tick N before any message delivery for
 *       tick N+1. This is the determinism load-bearing barrier: it prevents any region from
 *       observing a tick-N message before every source region has staged its tick-N messages.
 *   <li><b>Drain messages</b> — regions are drained in sorted region-id order. This is
 *       the deterministic routing invariant: inbox delivery order at the target is a pure
 *       function of source region ids, never of thread arrival order.
 *   <li><b>Route to target inboxes</b> — messages are grouped by target region id and
 *       delivered via {@link Region#deliverMessages}. Self-messages (A messages its own
 *       region) are routed back identically — this is the §1.6 latency-symmetry mechanism:
 *       intra-region and cross-region interactions both incur one-tick deferred delivery.
 * </ol>
 *
 * <h2>§1.6 invariant (region boundaries must not change outcomes)</h2>
 * <p>If interaction A→B goes through {@code commit.message(targetRegionId, payload)} in
 * both the co-regional and cross-regional cases, the routing protocol above guarantees
 * identical one-tick latency, identical inbox ordering, and identical RNG keying
 * (per-entity streams are region-id-independent — see §1.4). The world state is therefore
 * identical regardless of whether A and B are in the same region or different ones.
 *
 * <p>Implements {@link AutoCloseable} — closes all registered regions and the coordinator pool.
 */
public final class RegionCoordinator implements AutoCloseable {

    /**
     * Regions in insertion order. Deterministic drain order is achieved by sorting region
     * ids at drain time, not by relying on insertion order.
     */
    private final Map<Long, Region> regions = new LinkedHashMap<>();

    /**
     * Entity-addressed messages staged during the last tick, pending delivery at the START
     * of the next tick — after any between-tick repartition has updated entity locations.
     *
     * IMPORTANT: Do NOT resolve these at end-of-tick routing time. Resolving before
     * repartition strands the crossing-tick message in the pre-migration region, which
     * is the mixed-consumer inbox hazard this mechanism is designed to prevent (§1.6).
     * The late-binding (start-of-next-tick resolution) is load-bearing, not an accident.
     */
    private final List<CommitBuffer.EntityMessageOp> pendingEntityMessages = new ArrayList<>();

    private int parallelism = 1;

    /** B2: the snapshot every region reads this tick; applied at tick start, so split-off regions get it too. */
    private GameRuleSnapshot gameRules = GameRuleSnapshot.EMPTY;

    /** Freeze game rules for the next {@link #tick()} (call on the global thread, before the tick). */
    public void setGameRules(GameRuleSnapshot rules) {
        this.gameRules = (rules != null) ? rules : GameRuleSnapshot.EMPTY;
    }
    private ExecutorService pool = null;

    /**
     * Register a region. Must be called before the first tick.
     * @throws IllegalArgumentException if a region with this id already exists.
     */
    public void addRegion(Region region) {
        if (regions.containsKey(region.id())) {
            throw new IllegalArgumentException("Duplicate region id: " + region.id());
        }
        regions.put(region.id(), region);
    }

    /**
     * Split region {@code srcId}: move entities matching {@code movesToNew} into
     * {@code newRegion}, then register {@code newRegion} with this coordinator.
     *
     * <p>Must be called between ticks (not during {@link #tick()}). Component data
     * is copied atomically at the call site. {@code newRegion}'s scheduler must be
     * pre-configured with the appropriate systems before calling this method.
     *
     * <p>Entity component data is transferred via {@link ComponentStore#allComponentsOf};
     * the entity is then killed from {@code srcId}'s store. Pending inboxes are not
     * migrated — design systems to use region-addressed {@code commit.message} so that
     * the sender's region change does not require inbox migration (§1.6 model).
     *
     * @param srcId      id of the region to split
     * @param newRegion  pre-configured Region to receive the migrated entities
     * @param movesToNew predicate on entity id — {@code true} means the entity migrates
     * @throws IllegalArgumentException if {@code srcId} is unknown or {@code newRegion.id()} already registered
     */
    public void splitRegion(long srcId, Region newRegion, LongPredicate movesToNew) {
        Region src = regions.get(srcId);
        if (src == null) throw new IllegalArgumentException("Unknown region id: " + srcId);
        if (regions.containsKey(newRegion.id())) {
            throw new IllegalArgumentException("Duplicate region id: " + newRegion.id());
        }
        // entityIds() returns a copy, so killing during iteration is safe.
        for (long eid : src.store().entityIds()) {
            if (movesToNew.test(eid)) {
                List<Component> comps = src.store().allComponentsOf(eid);
                newRegion.store().spawn(eid, comps.toArray(new Component[0]));
                src.store().kill(eid);
            }
        }
        // Sync tick count so per-entity RNG streams are continuous across the split.
        // Without this, the new scheduler starts at tick 0, diverging from the global tick.
        newRegion.scheduler().setTickCount(src.scheduler().tickCount());
        regions.put(newRegion.id(), newRegion);
    }

    /**
     * Merge region {@code dissolvedId} into region {@code survivingId}: move all entities
     * from the dissolved region to the surviving region, then deregister the dissolved region.
     *
     * <p>Must be called between ticks (not during {@link #tick()}). Component data is
     * migrated atomically at the call site using the same {@link ComponentStore#allComponentsOf}
     * path as {@link #splitRegion}, so per-entity tick-count continuity is preserved without
     * any additional sync (both regions already co-tick at the same tick count).
     *
     * <p>The caller is responsible for pending-inbox migration: if the dissolved region has
     * inbox-consuming entities, call {@code survivingRegion.deliverMessages(dissolvedRegion.takePendingInbox())}
     * before calling this method so messages already staged for the dissolved region's inbox
     * follow the entities to the surviving region.
     *
     * @param dissolvedId  id of the region to dissolve; will be deregistered after migration
     * @param survivingId  id of the region that absorbs the dissolved region's entities
     * @throws IllegalArgumentException if either id is unknown, or if they are the same id
     */
    public void mergeRegion(long dissolvedId, long survivingId) {
        if (dissolvedId == survivingId) {
            throw new IllegalArgumentException(
                "Cannot merge a region into itself: id=" + dissolvedId);
        }
        Region dissolved = regions.get(dissolvedId);
        if (dissolved == null) {
            throw new IllegalArgumentException("Unknown dissolved region id: " + dissolvedId);
        }
        Region surviving = regions.get(survivingId);
        if (surviving == null) {
            throw new IllegalArgumentException("Unknown surviving region id: " + survivingId);
        }
        // Migrate all entities from the dissolved region to the surviving region.
        // entityIds() returns a copy, so killing during iteration is safe.
        for (long eid : dissolved.store().entityIds()) {
            List<Component> comps = dissolved.store().allComponentsOf(eid);
            surviving.store().spawn(eid, comps.toArray(new Component[0]));
            dissolved.store().kill(eid);
        }
        regions.remove(dissolvedId);
    }

    /**
     * A decision returned by the {@link SplitMergePolicy} after inspecting each region's
     * entity count. The coordinator executes decisions in the order returned by the policy;
     * the policy must ensure decisions are self-consistent (e.g., no two decisions reference
     * the same region id).
     *
     * <p>Use the factory methods {@link #split} and {@link #merge} to construct decisions.
     */
    public sealed interface SplitMergeDecision
            permits SplitMergeDecision.Split, SplitMergeDecision.Merge {

        /**
         * Split {@code srcRegionId}: entities matching {@code movesToNew} migrate to
         * {@code newRegion}. {@code newRegion} must be pre-configured with systems.
         * Delegates to {@link RegionCoordinator#splitRegion}.
         */
        record Split(long srcRegionId, Region newRegion, LongPredicate movesToNew)
                implements SplitMergeDecision {}

        /**
         * Merge {@code dissolvedId} into {@code survivingId}.
         * Delegates to {@link RegionCoordinator#mergeRegion}.
         */
        record Merge(long dissolvedId, long survivingId)
                implements SplitMergeDecision {}

        /** Factory for a split decision. */
        static SplitMergeDecision split(long srcRegionId, Region newRegion,
                                        LongPredicate movesToNew) {
            return new Split(srcRegionId, newRegion, movesToNew);
        }

        /** Factory for a merge decision. */
        static SplitMergeDecision merge(long dissolvedId, long survivingId) {
            return new Merge(dissolvedId, survivingId);
        }
    }

    /**
     * A policy function consulted by the coordinator at the end of every tick (after
     * message routing), before the next tick begins. The policy receives a snapshot of
     * each region's entity count (a {@link Map} from region id to count), and returns a
     * list of {@link SplitMergeDecision}s to execute. An empty list means no topology change.
     *
     * <p>This is the mod-facing hook: the engine calls the policy; the policy is provided
     * by the caller (a mod, or a test). The mechanism (migrate entities, sync tick counts)
     * is the engine's responsibility; the trigger criterion is the policy's responsibility.
     * Keeping mechanism and policy separate means the engine can guarantee §1.6 regardless
     * of what threshold the policy uses.
     *
     * <p>The policy is called on the coordinator thread (serial, post-barrier). It must not
     * call back into the coordinator during its execution. It must not retain a reference to
     * the count map between calls (the map is rebuilt each tick).
     */
    @FunctionalInterface
    public interface SplitMergePolicy {
        /** @param entityCountByRegion snapshot of entity counts per region id (unmodifiable) */
        List<SplitMergeDecision> decide(Map<Long, Long> entityCountByRegion);
    }

    /** The currently installed split/merge policy. Null means no dynamic topology changes. */
    private SplitMergePolicy splitMergePolicy = null;

    /**
     * A global, cross-region same-tick resolver — distinct from {@link SplitMergePolicy}.
     * Consulted once per tick, after every region has completed ticking (post-barrier), with
     * direct access to every region's {@link ComponentStore} at once.
     *
     * <p>This exists because a per-region {@link LatticeSystem} cannot resolve a same-tick,
     * cross-region interaction: a system's reads/writes are scoped to its own region's frozen
     * pre-phase snapshot (§1.2), so the only cross-region write path available to it is
     * {@code commit.message}/{@code commit.messageToEntity} — both one-tick-latency by design
     * (§1.6 latency symmetry). If the interaction must also resolve same-tick when co-regional
     * (to match a synchronous vanilla behaviour being carved), a per-region system is forced
     * into a same-tick-vs-next-tick contradiction between the co-regional and cross-regional
     * cases. A {@code MergeResolver} sidesteps this by not being region-scoped at all: it sees
     * every region in one call, so its output cannot depend on how entities are partitioned
     * (§1.6 holds by construction, not by matching latencies).
     *
     * <p>Implementations apply writes/kills directly to the supplied stores — no staging
     * protocol is needed because this runs serially on the GlobalTickThread after the tick
     * barrier, the same trust boundary {@link #mergeRegion}/{@link #splitRegion} already rely on.
     */
    @FunctionalInterface
    public interface MergeResolver {
        /** @param storesByRegion every region's store, one entry per registered region */
        void resolve(List<ComponentStore> storesByRegion);
    }

    /** The currently installed merge resolver. Null means no cross-region merge resolution. */
    private MergeResolver mergeResolver = null;

    /**
     * Install a {@link MergeResolver}. Consulted once per tick after all regions complete
     * ticking. Pass {@code null} to disable.
     */
    public void setMergeResolver(MergeResolver resolver) {
        this.mergeResolver = resolver;
    }

    /**
     * Install a {@link SplitMergePolicy} for dynamic topology management. The policy is
     * consulted once per tick after message routing. Pass {@code null} to disable.
     *
     * <p>The policy runs on the calling thread of {@link #tick()} (the GlobalTickThread in
     * production). It must be fast (no I/O, no blocking).
     */
    public void setSplitMergePolicy(SplitMergePolicy policy) {
        this.splitMergePolicy = policy;
    }

    /**
     * Re-partition entities across regions based on their spatial {@link Position} component.
     *
     * <p>For each entity that carries a {@link Position} component, the assigner is applied to
     * determine the target region. Entities found in the wrong region are migrated (component
     * data only). Pending inbox messages are <em>not</em> transferred — that is the caller's
     * responsibility for inbox-consuming entities that migrate (use
     * {@link Region#takePendingInbox()} / {@link Region#deliverMessages}).
     *
     * <p>Idempotent: if no entity is in the wrong region this is a no-op.
     * Must be called between ticks. All region ids returned by the assigner must be registered.
     *
     * @param assigner pure function: {@link Position} → target region id (must be registered)
     * @throws IllegalArgumentException if the assigner returns an unregistered region id
     */
    public void repartitionByPosition(Function<Position, Long> assigner) {
        record Migration(long entityId, long srcRegionId, long dstRegionId) {}
        List<Migration> migrations = new ArrayList<>();

        for (long srcId : List.copyOf(regions.keySet())) {
            Region src = regions.get(srcId);
            for (long eid : src.store().entityIds()) {
                Position pos = src.store().get(eid, Position.class);
                if (pos == null) continue;
                long dstId = assigner.apply(pos);
                if (!regions.containsKey(dstId)) {
                    throw new IllegalArgumentException(
                        "Assigner returned unregistered region id " + dstId + " for entity " + eid);
                }
                if (dstId != srcId) {
                    migrations.add(new Migration(eid, srcId, dstId));
                }
            }
        }

        for (Migration m : migrations) {
            Region src = regions.get(m.srcRegionId());
            Region dst = regions.get(m.dstRegionId());
            List<Component> comps = src.store().allComponentsOf(m.entityId());
            dst.store().spawn(m.entityId(), comps.toArray(new Component[0]));
            src.store().kill(m.entityId());
            // No tick-count sync needed: both regions already co-tick at the same tick count.
        }
    }

    /**
     * Set the number of parallel threads for ticking regions concurrently (axis A).
     * {@code 1} (default) ticks regions serially on the calling thread.
     * Do not call mid-tick.
     */
    public void setParallelism(int cores) {
        if (cores < 1) throw new IllegalArgumentException("cores must be >= 1, got " + cores);
        if (pool != null) { pool.shutdown(); pool = null; }
        parallelism = cores;
        if (cores > 1) pool = Executors.newFixedThreadPool(cores);
    }

    /**
     * Run one tick across all regions: resolve entity-messages → tick → barrier → drain → route.
     *
     * <h2>Per-tick protocol</h2>
     * <ol>
     *   <li><b>Build entity→region index</b> — scans current stores; reflects any repartition
     *       that ran after the previous tick.
     *   <li><b>Deliver pending entity-addressed messages</b> — resolved to each entity's current
     *       region now (after repartition), so messages follow migrating entities (§1.6). See
     *       {@link #pendingEntityMessages} for why this cannot be merged with end-of-tick routing.
     *   <li><b>Tick all regions</b> — possibly in parallel (axis A).
     *   <li><b>Global barrier</b> — all regions complete before any routing.
     *   <li><b>Drain and route region-addressed messages</b> in sorted-region-id order.
     *   <li><b>Collect entity-addressed messages</b> into {@link #pendingEntityMessages} for the
     *       next tick's start-of-tick delivery.
     * </ol>
     */
    public void tick() {
        // 1. Build entity→region index from current stores (post-repartition state).
        Map<Long, Long> entityToRegion = buildEntityToRegion();

        // 2. Deliver pending entity-addressed messages from the previous tick, resolved now
        //    that repartition has updated entity locations. Grouped by target region in
        //    pendingEntityMessages insertion order (which is sorted-source-region-id order
        //    from step 6 of the previous tick) for determinism.
        if (!pendingEntityMessages.isEmpty()) {
            Map<Long, List<Object>> byEntity = new LinkedHashMap<>();
            for (CommitBuffer.EntityMessageOp op : pendingEntityMessages) {
                Long targetRegion = entityToRegion.get(op.targetEntityId());
                if (targetRegion != null) {
                    byEntity.computeIfAbsent(targetRegion, k -> new ArrayList<>())
                            .add(op.payload());
                }
                // Entity not found → message silently dropped (entity killed between ticks).
            }
            pendingEntityMessages.clear();
            for (Map.Entry<Long, List<Object>> entry : byEntity.entrySet()) {
                Region target = regions.get(entry.getKey());
                if (target != null) target.deliverMessages(entry.getValue());
            }
        }

        // 3. Tick all regions, possibly in parallel (axis A), all reading the same frozen rules.
        for (Region r : regions.values()) r.scheduler().setGameRules(gameRules);
        if (pool != null) {
            List<Future<?>> futures = new ArrayList<>(regions.size());
            for (Region r : regions.values()) {
                futures.add(pool.submit(r::tick));
            }
            awaitAll(futures);
        } else {
            for (Region r : regions.values()) r.tick();
        }

        // 4. Drain all staged messages in deterministic sorted-region-id order.
        List<Long> sortedIds = new ArrayList<>(regions.keySet());
        Collections.sort(sortedIds);

        List<CommitBuffer.MessageOp> allMessages = new ArrayList<>();
        for (long id : sortedIds) {
            allMessages.addAll(regions.get(id).drainMessages());
            pendingEntityMessages.addAll(regions.get(id).drainEntityMessages()); // 6.
        }

        // 5. Route region-addressed messages to target region inboxes.
        //    Self-messages (targetRegion == sourceRegion) are routed back identically —
        //    same one-tick latency as cross-region messages (§1.6 latency symmetry).
        Map<Long, List<Object>> byTarget = new LinkedHashMap<>();
        for (CommitBuffer.MessageOp msg : allMessages) {
            byTarget.computeIfAbsent(msg.targetRegion(), k -> new ArrayList<>())
                    .add(msg.payload());
        }
        for (Map.Entry<Long, List<Object>> entry : byTarget.entrySet()) {
            Region target = regions.get(entry.getKey());
            if (target != null) {
                target.deliverMessages(entry.getValue());
            }
            // Messages targeting unknown regions are silently dropped (region may not
            // exist yet during split/merge; Phase 4b will handle the gap window).
        }
        // Entity-addressed messages (step 6) are in pendingEntityMessages; delivered next tick.

        // 6b. Global same-tick merge resolution (if installed). Runs after every region has
        //     ticked and committed, with a view spanning every region's store, so the same
        //     interaction resolves identically whether its participants are co-regional or
        //     cross-regional (§1.6) — see MergeResolver's javadoc for why this cannot be a
        //     per-region system.
        if (mergeResolver != null) {
            List<ComponentStore> allStores = new ArrayList<>(regions.size());
            for (Region r : regions.values()) allStores.add(r.store());
            mergeResolver.resolve(allStores);
        }

        // 7. If a split/merge policy is installed, consult it and execute its decisions.
        //    Called after routing (post-barrier, post-drain) so the policy sees the world
        //    state as of the end of this tick. Decisions execute in policy-returned order
        //    on the calling thread (serial, deterministic).
        if (splitMergePolicy != null) {
            Map<Long, Long> countSnapshot = buildEntityCountSnapshot();
            List<SplitMergeDecision> decisions = splitMergePolicy.decide(
                Collections.unmodifiableMap(countSnapshot));
            if (decisions != null) {
                for (SplitMergeDecision decision : decisions) {
                    switch (decision) {
                        case SplitMergeDecision.Split s ->
                            splitRegion(s.srcRegionId(), s.newRegion(), s.movesToNew());
                        case SplitMergeDecision.Merge m -> {
                            // The policy-driven merge is the engine acting as caller.
                            // Migrate the dissolved region's pending inbox to the surviving
                            // region BEFORE mergeRegion deregisters it — this is the §1.6
                            // inbox-migration invariant. Without this, a region-addressed
                            // message delivered to the dissolved region's inbox in step 5
                            // (routing, same tick) would be silently lost after the merge,
                            // because the pendingInbox lives on the Region object that is
                            // about to be deregistered. mergeRegion's own contract (like
                            // splitRegion's) leaves inbox migration to the caller; when the
                            // ENGINE is the caller via the policy path, it must do it here.
                            Region dissolved = regions.get(m.dissolvedId());
                            Region surviving = regions.get(m.survivingId());
                            if (dissolved != null && surviving != null) {
                                surviving.deliverMessages(dissolved.takePendingInbox());
                            }
                            mergeRegion(m.dissolvedId(), m.survivingId());
                        }
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        if (pool != null) { pool.shutdown(); pool = null; }
        for (Region r : regions.values()) r.close();
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private Map<Long, Long> buildEntityCountSnapshot() {
        Map<Long, Long> counts = new LinkedHashMap<>();
        for (Map.Entry<Long, Region> entry : regions.entrySet()) {
            counts.put(entry.getKey(), (long) entry.getValue().store().entityIds().length);
        }
        return counts;
    }

    private Map<Long, Long> buildEntityToRegion() {
        Map<Long, Long> map = new HashMap<>();
        for (Map.Entry<Long, Region> entry : regions.entrySet()) {
            for (long eid : entry.getValue().store().entityIds()) {
                map.put(eid, entry.getKey());
            }
        }
        return map;
    }

    private static void awaitAll(List<Future<?>> futures) {
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Coordinator interrupted waiting for region tick", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) throw re;
                if (cause instanceof Error err) throw err;
                throw new RuntimeException("Region tick threw", cause);
            }
        }
    }
}
