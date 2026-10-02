package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Phase scheduler with entity-range parallel fan-out (Phase 3).
 *
 * <h2>Parallelism model</h2>
 * <p>Default {@code parallelism=1} is fully serial — identical behaviour to Phase 1/2.
 * Call {@link #setParallelism(int)} with {@code cores > 1} to fan out declared systems:
 * each system's matching entity set is split into N contiguous chunks (one per core) and
 * submitted to a fixed thread pool. This is entity-range (data) parallelism — the same
 * system logic runs in parallel over disjoint entity slices. Opaque systems always run
 * serial on the caller thread regardless of the parallelism setting.
 *
 * <h2>Snapshot removal</h2>
 * <p>No per-phase store snapshot copy is made. The live store is safe to read concurrently
 * during compute because all writes are deferred to thread-local {@link CommitBuffer}s;
 * {@link #applyCommits} runs only after the join, on the caller thread. Between phases,
 * {@code applyCommits} updates the live store, so the next phase naturally sees the
 * committed writes from the previous phase.
 *
 * <h2>Determinism</h2>
 * <p>Commit order is independent of execution order: {@link #applyCommits} sorts all write
 * ops by {@code (systemPriority, systemId, entityId, componentType)} before applying,
 * so the result is identical at every core count. Entity chunks are contiguous in-order
 * slices of the sorted entity array — the commit sort then reproduces the same total
 * order regardless of which thread processed which chunk.
 *
 * <p>Implements {@link AutoCloseable} — call {@link #close()} (or use try-with-resources)
 * to shut down the thread pool when done.
 *
 * <p>Unresolved intra-phase conflicts among declared systems are a hard error (§3.4).
 */
public final class PhaseScheduler implements AutoCloseable {

    private record Registration(
        String id,
        LatticeSystem system,
        Access access,
        Phase phase,
        int priority,
        boolean once
    ) {}

    private final List<Registration> registrations = new ArrayList<>();
    private final ComponentStore store;
    private long worldSeed  = 0L;
    private long tickCount  = 0L;
    private int  parallelism = 1;
    private ExecutorService pool = null;

    // Per-tick timing accumulators (summed across all phases, reset each tick).
    // computeNs = time inside submit→join (parallel compute); commitNs = time inside applyCommits.
    private long accComputeNs;
    private long accCommitNs;
    private long lastComputeNs;
    private long lastCommitNs;

    /** Pending region-addressed messages from the last completed tick. Cleared at tick start. */
    private final List<CommitBuffer.MessageOp> pendingMessages = new ArrayList<>();

    /** Pending entity-addressed messages from the last completed tick. Cleared at tick start. */
    private final List<CommitBuffer.EntityMessageOp> pendingEntityMessages = new ArrayList<>();

    /** Block updates enqueued this tick; drained into cascade sub-phases after the main loop. */
    private final List<BlockUpdateEntry> pendingBlockUpdates = new ArrayList<>();

    /** Block-state writes staged this tick (§2.1); drained by the host after tick() to apply to the Level. */
    private final List<CommitBuffer.BlockSetOp> pendingBlockWrites = new ArrayList<>();

    /** Max cascade sub-phases per tick; updates beyond this depth are dropped (§2.5). */
    private int maxCascadeDepth = 8;

    /** Partitioner for block-update cascade; default is serial identity. */
    private BlockUpdatePartitioner blockUpdatePartitioner = BlockUpdatePartitioner.IDENTITY;

    /**
     * Messages delivered to this region before the current tick (populated by
     * {@link RegionCoordinator} or {@link Region#deliverMessages}). Immutable during
     * execution; reset to empty at tick start.
     */
    private List<Object> currentInbox = Collections.emptyList();

    /** Frozen block data for the current tick (§2.1). Set once per tick via {@link #setBlockSource}. */
    private BlockSource currentBlockSource = BlockSource.NONE;

    /** Game rules frozen for the current tick (B2). Set per tick via {@link #setGameRules}. */
    private GameRuleSnapshot currentGameRules = GameRuleSnapshot.EMPTY;

    public PhaseScheduler(ComponentStore store) {
        this.store = store;
    }

    /**
     * Set the number of threads used for parallel entity-range fan-out within a phase.
     * {@code cores=1} (the default) keeps fully serial behaviour.
     * {@code cores>1} creates a fixed thread pool; each declared system's entity set is
     * split into at most {@code cores} chunks that run concurrently. Opaque systems always
     * run serial on the caller thread.
     * Safe to call before the first tick; do not call mid-tick.
     */
    public void setParallelism(int cores) {
        if (cores < 1) throw new IllegalArgumentException("cores must be >= 1, got " + cores);
        if (pool != null) {
            pool.shutdown();
            pool = null;
        }
        parallelism = cores;
        if (cores > 1) {
            pool = Executors.newFixedThreadPool(cores);
        }
    }

    /** Shut down the thread pool if one was created via {@link #setParallelism}. */
    @Override
    public void close() {
        if (pool != null) {
            pool.shutdown();
            pool = null;
        }
    }

    /**
     * Set the maximum number of BLOCK_FX cascade sub-phases per tick.
     * Updates that remain in the queue after this many hops are dropped (§2.5 "bounded
     * sub-phases per tick"). Default is 8. Must be called before the first tick.
     */
    public void setMaxCascadeDepth(int depth) {
        if (depth < 0) throw new IllegalArgumentException("maxCascadeDepth must be >= 0");
        maxCascadeDepth = depth;
    }

    /**
     * Set the block-update partitioner used during cascade sub-phases.
     * Default is {@link BlockUpdatePartitioner#IDENTITY} (serial, always correct).
     * Must be set before the first tick; changing mid-run voids determinism.
     */
    public void setBlockUpdatePartitioner(BlockUpdatePartitioner p) {
        this.blockUpdatePartitioner = (p != null) ? p : BlockUpdatePartitioner.IDENTITY;
    }

    /**
     * Set the world seed used to key per-system RNG streams (§1.4).
     * Must be called before the first tick; changing mid-run voids determinism.
     */
    public void setWorldSeed(long seed) {
        this.worldSeed = seed;
    }

    /**
     * Set the starting tick counter. Call this when a scheduler begins life mid-game
     * (e.g. after {@link RegionCoordinator#splitRegion}) to align its RNG streams with the
     * source region's tick count. The next call to {@link #tick()} will use this value as
     * the tick key for {@link LatticeRng#forSystem}, then increment it.
     *
     * <p>{@link RegionCoordinator#splitRegion} calls this automatically; external callers
     * only need it for custom coordinator-level setups.
     */
    public void setTickCount(long tick) {
        this.tickCount = tick;
    }

    /** Returns the number of ticks this scheduler has completed. */
    public long tickCount() {
        return tickCount;
    }

    /**
     * Set the inbox for the upcoming tick. Called by {@link RegionCoordinator} (or
     * {@link Region#deliverMessages}) before {@link #tick()}. The list must not be
     * mutated after this call; it is exposed read-only to systems via
     * {@link View#inbox()}.
     */
    public void setInbox(List<Object> inbox) {
        this.currentInbox = inbox != null ? Collections.unmodifiableList(inbox) : Collections.emptyList();
    }

    /**
     * Set the frozen block source for the upcoming tick (§2.1).
     * Called by {@link io.github.mainulf.lattice.LatticeServer#syncFromMC} after each
     * {@link RegionBlockSnapshot#capture} so systems can call {@link View#blocks()} during
     * their {@code run()} without any live {@code Level} access.
     * The same {@code source} instance is reused every tick (capture/clear cycles its data
     * in place); it is safe to set once at construction and leave it.
     */
    public void setGameRules(GameRuleSnapshot rules) {
        this.currentGameRules = (rules != null) ? rules : GameRuleSnapshot.EMPTY;
    }

    public void setBlockSource(BlockSource source) {
        this.currentBlockSource = (source != null) ? source : BlockSource.NONE;
    }

    /**
     * Drain and return region-addressed messages staged during the last tick.
     * The region infrastructure calls this to route messages to target inboxes.
     */
    public List<CommitBuffer.MessageOp> drainMessages() {
        List<CommitBuffer.MessageOp> out = new ArrayList<>(pendingMessages);
        pendingMessages.clear();
        return out;
    }

    /**
     * Drain and return entity-addressed messages staged during the last tick.
     * The coordinator defers resolution to the start of the next tick, after any
     * between-tick repartition, so messages follow migrating entities (§1.6).
     */
    public List<CommitBuffer.EntityMessageOp> drainEntityMessages() {
        List<CommitBuffer.EntityMessageOp> out = new ArrayList<>(pendingEntityMessages);
        pendingEntityMessages.clear();
        return out;
    }

    /**
     * Drain and return block-state writes staged during the last tick (§2.1), sorted into the
     * deterministic apply order {@code (systemPriority, systemId, position)}. The host applies
     * them to the live {@code Level} after {@code tick()} returns; last writer wins per position
     * because equal positions sort adjacently and are applied in order. The returned list is a
     * fresh copy; the internal buffer is cleared. Returns an empty list if no writes were staged.
     */
    public List<BlockWrite> drainBlockWrites() {
        List<CommitBuffer.BlockSetOp> ops = new ArrayList<>(pendingBlockWrites);
        pendingBlockWrites.clear();
        ops.sort(Comparator
            .comparingInt(CommitBuffer.BlockSetOp::systemPriority)
            .thenComparing(CommitBuffer.BlockSetOp::systemId)
            .thenComparing(CommitBuffer.BlockSetOp::pos));
        List<BlockWrite> out = new ArrayList<>(ops.size());
        for (CommitBuffer.BlockSetOp op : ops) {
            out.add(new BlockWrite(op.pos(), op.blockStateId()));
        }
        return out;
    }

    /**
     * Register a system with an explicit id, access declaration, phase, and priority.
     * Systems registered with {@link Access#OPAQUE} run serial with full store access.
     */
    public void register(String id, LatticeSystem system, Access access, Phase phase, int priority) {
        registrations.add(new Registration(id, system, access, phase, priority, false));
    }

    /**
     * Register a declared system that runs exactly once per tick even in parallel mode — never
     * split into entity chunks. For systems driven by the inbox rather than by an entity query
     * (§2.8 observation handlers): chunking would deliver each event once per chunk, or not at
     * all when no entity matches the read set.
     */
    public void registerOnce(String id, LatticeSystem system, Access access, Phase phase, int priority) {
        registrations.add(new Registration(id, system, access, phase, priority, true));
    }

    /**
     * Convenience: reflect the {@link SystemDef} annotation and the public static
     * {@code ACCESS} field from the class and register accordingly.
     */
    public void register(String id, LatticeSystem system) {
        Class<?> cls = system.getClass();
        SystemDef def = cls.getAnnotation(SystemDef.class);
        if (def == null) {
            throw new IllegalArgumentException(cls.getName() + " is missing @SystemDef");
        }
        register(id, system, accessOf(cls), def.phase(), def.priority());
    }

    /**
     * The class's public static {@code ACCESS}, or {@link Access#OPAQUE} if it declares none
     * (§3.3 enforcement gradient). An {@code ACCESS} that exists but is not public static — a
     * Kotlin companion {@code val} without {@code @JvmField} — is an error, not a silent opaque.
     */
    public static Access accessOf(Class<?> cls) {
        try {
            return (Access) cls.getField("ACCESS").get(null);
        } catch (NoSuchFieldException e) {
            boolean declared;
            try { cls.getDeclaredField("ACCESS"); declared = true; }
            catch (NoSuchFieldException e2) { declared = false; }
            if (declared) {
                throw new IllegalStateException(cls.getName() + ".ACCESS is not public static"
                    + " (Kotlin: annotate the companion val with @JvmField)");
            }
            return Access.OPAQUE;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot read ACCESS field on " + cls.getName(), e);
        }
    }

    /**
     * Check every phase for unresolved intra-phase conflicts now, instead of at the first tick.
     * The mod loader calls this after installing mod systems so a conflict is a startup error.
     */
    public void validate() {
        for (Phase phase : Phase.values()) {
            validateNoAmbiguities(registrations.stream().filter(r -> r.phase() == phase)
                .sorted(Comparator.comparingInt(Registration::priority).thenComparing(Registration::id))
                .toList());
        }
    }

    /** Run one full tick: every phase in enum order, followed by BLOCK_FX cascade sub-phases. */
    public void tick() {
        pendingMessages.clear();
        pendingEntityMessages.clear();
        pendingBlockUpdates.clear();
        pendingBlockWrites.clear();
        accComputeNs = 0;
        accCommitNs  = 0;
        // Capture the inbox snapshot for this tick; reset for next tick.
        List<Object> tickInbox = currentInbox;
        currentInbox = Collections.emptyList();
        for (Phase phase : Phase.values()) {
            runPhase(phase, tickInbox);
        }
        // Block-update cascade sub-phases (§2.5). Position-sorted, partition-parallel if a
        // partitioner is registered. Updates beyond maxCascadeDepth are dropped.
        // NOTE: cascade BLOCK_FX runs re-derive the same RNG stream (tickCount not yet
        // incremented), so a cascade system draws identical values each hop — documented
        // limitation; do not rely on RNG within cascade handlers.
        int depth = 0;
        while (!pendingBlockUpdates.isEmpty() && depth < maxCascadeDepth) {
            List<BlockUpdateEntry> batch = new ArrayList<>(pendingBlockUpdates);
            pendingBlockUpdates.clear();
            batch.sort(Comparator.comparing(BlockUpdateEntry::pos));
            runCascadePartitions(blockUpdatePartitioner.partition(batch));
            depth++;
        }
        pendingBlockUpdates.clear(); // drop any remaining updates that exceeded max depth
        tickCount++;
        lastComputeNs = accComputeNs;
        lastCommitNs  = accCommitNs;
    }

    /** Nanoseconds spent in the submit→join (parallel compute) during the last tick. */
    public long lastTickComputeNs() { return lastComputeNs; }

    /** Nanoseconds spent in {@code applyCommits} (serial commit) during the last tick. */
    public long lastTickCommitNs()  { return lastCommitNs; }

    // ── Internal ──────────────────────────────────────────────────────────────

    private void runPhase(Phase phase, List<Object> inbox) {
        List<Registration> inPhase = registrations.stream()
            .filter(r -> r.phase() == phase)
            .sorted(Comparator.comparingInt(Registration::priority)
                .thenComparing(Registration::id))
            .toList();

        if (inPhase.isEmpty()) return;

        validateNoAmbiguities(inPhase);

        // No snapshot copy: writes go to CommitBuffers; applyCommits runs after the join
        // on the caller thread, so the live store is frozen during compute (§1.2).
        long t0 = System.nanoTime();
        List<CommitBuffer> buffers = (pool != null)
            ? runPhaseParallel(inPhase, inbox)
            : runPhaseSerial(inPhase, inbox);
        long t1 = System.nanoTime();
        applyCommits(buffers);
        long t2 = System.nanoTime();

        accComputeNs += t1 - t0;
        accCommitNs  += t2 - t1;
    }

    private List<CommitBuffer> runPhaseSerial(List<Registration> inPhase, List<Object> inbox) {
        List<CommitBuffer> buffers = new ArrayList<>(inPhase.size());
        for (Registration reg : inPhase) {
            buffers.add(executeSystem(reg, inbox));
        }
        return buffers;
    }

    /**
     * Entity-range parallel fan-out. For each declared system:
     * <ol>
     *   <li>Compute the matching entity array on the caller thread (hoisted intersect —
     *       avoids per-entity binary searches inside the hot parallel path).
     *   <li>Split that sorted array into at most {@code parallelism} contiguous chunks.
     *   <li>Submit one task per chunk to the pool; each task runs the system over its slice
     *       via a {@link ChunkedView} that returns the precomputed slice in O(1).
     * </ol>
     * Opaque systems run synchronously on the caller thread regardless.
     *
     * <p>DETERMINISM LOAD-BEARING: chunks are contiguous in-order slices of the sorted
     * entity array, collected back in submission order. The commit sort
     * {@code (priority, systemId, entityId, type)} then reproduces the same total order
     * at every core count, making execution order invisible to results.
     */
    private List<CommitBuffer> runPhaseParallel(List<Registration> inPhase, List<Object> inbox) {
        List<Future<CommitBuffer>> futures = new ArrayList<>();

        for (Registration reg : inPhase) {
            if (reg.access().isOpaque()) {
                futures.add(CompletableFuture.completedFuture(executeSystem(reg, inbox)));
            } else if (reg.once()) {
                futures.add(pool.submit(() -> executeSystem(reg, inbox)));
            } else {
                // Hoist entity-type intersection to caller thread.
                long[] matching = precomputeMatchingEntities(reg);
                int m = matching.length;
                if (m == 0) continue;
                int chunks    = Math.min(parallelism, m);
                int chunkSize = (m + chunks - 1) / chunks;
                for (int start = 0; start < m; start += chunkSize) {
                    long[] chunk = Arrays.copyOfRange(matching, start, Math.min(start + chunkSize, m));
                    futures.add(pool.submit(() -> executeSystemChunk(reg, chunk, inbox)));
                }
            }
        }

        List<CommitBuffer> buffers = new ArrayList<>(futures.size());
        for (Future<CommitBuffer> f : futures) {
            try {
                buffers.add(f.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Scheduler interrupted during parallel phase execution", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException re) throw re;
                if (cause instanceof Error err) throw err;
                throw new RuntimeException("System threw during parallel phase execution", cause);
            }
        }
        return buffers;
    }

    /**
     * Precompute the entity IDs that match this system's READ types.
     * Run on the caller thread before chunk submission so workers pay O(1) for query().
     *
     * <p>Only READ components are used for pre-filtering: write-only components (e.g. a tag
     * that a system adds for the first time) do not exist on entities before the system runs,
     * so including them in the intersection would yield zero results for any system that
     * creates new component types. Systems query entities via READ types in their
     * {@link LatticeSystem#run} body; the pre-computed set must match that query semantics.
     */
    @SuppressWarnings("unchecked")
    private long[] precomputeMatchingEntities(Registration reg) {
        Set<Class<? extends Component>> readSet = reg.access().reads();
        if (readSet.isEmpty()) return store.entityIds();
        return store.query(readSet.toArray(new Class[0]));
    }

    /**
     * Execute a system over the full entity set (serial path and opaque parallel path).
     * Sets {@code IN_SYSTEM_THREAD} only for declared (non-opaque) systems.
     */
    private CommitBuffer executeSystem(Registration reg, List<Object> inbox) {
        LatticeRng   rng = LatticeRng.forSystem(worldSeed, tickCount, reg.id());
        CommitBuffer buf = new CommitBuffer(reg.id(), reg.priority(), reg.access());
        boolean isDeclared = !reg.access().isOpaque();
        if (isDeclared) LatticeRng.IN_SYSTEM_THREAD.set(Boolean.TRUE);
        try {
            reg.system().run(
                new SnapshotView(store, reg.access(), rng, inbox, currentBlockSource, currentGameRules), buf);
        } finally {
            if (isDeclared) LatticeRng.IN_SYSTEM_THREAD.remove();
        }
        return buf;
    }

    /**
     * Execute a system over a precomputed entity chunk (entity-range parallel path).
     * Always a declared (non-opaque) system, so IN_SYSTEM_THREAD is always set.
     */
    private CommitBuffer executeSystemChunk(Registration reg, long[] chunkEntities, List<Object> inbox) {
        LatticeRng   rng = LatticeRng.forSystem(worldSeed, tickCount, reg.id());
        CommitBuffer buf = new CommitBuffer(reg.id(), reg.priority(), reg.access());
        LatticeRng.IN_SYSTEM_THREAD.set(Boolean.TRUE);
        try {
            reg.system().run(
                new ChunkedView(store, reg.access(), rng, chunkEntities, inbox, currentBlockSource), buf);
        } finally {
            LatticeRng.IN_SYSTEM_THREAD.remove();
        }
        return buf;
    }

    /**
     * Detect unresolved conflicts among DECLARED systems in the same phase.
     * Opaque systems are always serial and may coexist in any phase freely.
     * A conflict between two declared systems is a hard error (§3.4).
     */
    private void validateNoAmbiguities(List<Registration> inPhase) {
        for (int i = 0; i < inPhase.size(); i++) {
            for (int j = i + 1; j < inPhase.size(); j++) {
                Registration a = inPhase.get(i);
                Registration b = inPhase.get(j);
                if (a.access().isOpaque() || b.access().isOpaque()) continue;
                if (a.access().conflictsWith(b.access())) {
                    throw new IllegalStateException(
                        "Unresolved intra-phase conflict between systems '" + a.id() +
                        "' and '" + b.id() + "' in phase " + a.phase() +
                        ". Assign them to separate phases (§3.4).");
                }
            }
        }
    }

    /**
     * Apply all staged commits to the live store in the deterministic order (§1.2):
     *   1. Spawns (no ordering needed — new entities, no conflict possible)
     *   2. Sets/Removes: (systemPriority ASC, systemId ASC, entityId ASC, componentType.name ASC)
     *      — last in this order wins for same (entity, type) cell
     *   3. Kills — trump all writes (kill always wins)
     */
    private void applyCommits(List<CommitBuffer> buffers) {
        // 1. Spawns
        for (CommitBuffer buf : buffers) {
            for (CommitBuffer.SpawnOp op : buf.spawns()) {
                store.spawn(op.entity(), op.components());
            }
        }

        // 2a. Sets — collect, sort, apply last-writer-wins
        List<CommitBuffer.SetOp> allSets = new ArrayList<>();
        for (CommitBuffer buf : buffers) allSets.addAll(buf.sets());
        allSets.sort(Comparator
            .comparingInt(CommitBuffer.SetOp::systemPriority)
            .thenComparing(CommitBuffer.SetOp::systemId)
            .thenComparingLong(CommitBuffer.SetOp::entity)
            .thenComparing(op -> op.value().getClass().getName()));
        for (CommitBuffer.SetOp op : allSets) {
            store.set(op.entity(), op.value());
        }

        // 2b. Removes
        List<CommitBuffer.RemoveOp> allRemoves = new ArrayList<>();
        for (CommitBuffer buf : buffers) allRemoves.addAll(buf.removes());
        allRemoves.sort(Comparator
            .comparingInt(CommitBuffer.RemoveOp::systemPriority)
            .thenComparing(CommitBuffer.RemoveOp::systemId)
            .thenComparingLong(CommitBuffer.RemoveOp::entity)
            .thenComparing(op -> op.type().getName()));
        for (CommitBuffer.RemoveOp op : allRemoves) {
            store.remove(op.entity(), op.type());
        }

        // 3. Kills — trump writes
        List<CommitBuffer.KillOp> allKills = new ArrayList<>();
        for (CommitBuffer buf : buffers) allKills.addAll(buf.kills());
        allKills.sort(Comparator
            .comparingInt(CommitBuffer.KillOp::systemPriority)
            .thenComparing(CommitBuffer.KillOp::systemId)
            .thenComparingLong(CommitBuffer.KillOp::entity));
        for (CommitBuffer.KillOp op : allKills) {
            store.kill(op.entity());
        }

        // 4. Cross-region messages — accumulate for drain(); not applied locally
        for (CommitBuffer buf : buffers) {
            pendingMessages.addAll(buf.messages());
            pendingEntityMessages.addAll(buf.entityMessages());
        }

        // 5. Block update ops — collect for the cascade loop in tick()
        for (CommitBuffer buf : buffers) {
            for (CommitBuffer.BlockUpdateOp op : buf.blockUpdateOps()) {
                pendingBlockUpdates.add(new BlockUpdateEntry(op.pos(), op.payload()));
            }
        }

        // 6. Block-state writes (§2.1) — accumulate for the whole tick; applied to the Level
        // by the host after tick() via drainBlockWrites(). Not applied to any ECS state and
        // never observed by this tick's block reads (which come from the frozen snapshot).
        for (CommitBuffer buf : buffers) {
            pendingBlockWrites.addAll(buf.blockSets());
        }
    }

    /**
     * Run a sorted-and-partitioned batch of block updates as BLOCK_FX cascade sub-phases.
     *
     * <p>Serial path (single partition or no pool): each partition runs serially via
     * {@link #runPhaseSerial}. Parallel path (pool present + multiple partitions): each
     * partition runs serially on a pool thread concurrently with other partitions. Within a
     * partition, entity-range parallelism is intentionally not applied — parallelism here is
     * at the partition level (independent networks), not the entity level.
     */
    private void runCascadePartitions(List<List<BlockUpdateEntry>> partitions) {
        List<Registration> blockFxSystems = registrations.stream()
            .filter(r -> r.phase() == Phase.BLOCK_FX)
            .sorted(Comparator.comparingInt(Registration::priority).thenComparing(Registration::id))
            .toList();
        if (blockFxSystems.isEmpty()) return;
        validateNoAmbiguities(blockFxSystems);

        if (pool != null && partitions.size() > 1) {
            // Each partition executes serially on a pool thread (partition-level parallelism).
            List<Future<List<CommitBuffer>>> futures = new ArrayList<>(partitions.size());
            for (List<BlockUpdateEntry> partition : partitions) {
                if (partition.isEmpty()) continue;
                List<Object> inbox = List.copyOf(partition);
                futures.add(pool.submit(() -> runPhaseSerial(blockFxSystems, inbox)));
            }
            List<CommitBuffer> allBuffers = new ArrayList<>();
            long t0 = System.nanoTime();
            for (Future<List<CommitBuffer>> f : futures) {
                try {
                    allBuffers.addAll(f.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Cascade interrupted during partition execution", e);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof RuntimeException re) throw re;
                    if (cause instanceof Error err) throw err;
                    throw new RuntimeException("System threw during cascade partition execution", cause);
                }
            }
            long t1 = System.nanoTime();
            applyCommits(allBuffers);
            long t2 = System.nanoTime();
            accComputeNs += t1 - t0;
            accCommitNs  += t2 - t1;
        } else {
            for (List<BlockUpdateEntry> partition : partitions) {
                if (partition.isEmpty()) continue;
                List<Object> inbox = List.copyOf(partition);
                long t0 = System.nanoTime();
                List<CommitBuffer> buffers = runPhaseSerial(blockFxSystems, inbox);
                long t1 = System.nanoTime();
                applyCommits(buffers);
                long t2 = System.nanoTime();
                accComputeNs += t1 - t0;
                accCommitNs  += t2 - t1;
            }
        }
    }
}
