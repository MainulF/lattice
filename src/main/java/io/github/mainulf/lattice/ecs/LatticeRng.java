package io.github.mainulf.lattice.ecs;

import java.util.SplittableRandom;

/**
 * Deterministic per-system RNG (§1.4 / §2.6).
 *
 * <p>The scheduler derives one {@code LatticeRng} per system execution from
 * {@code (worldSeed, tick, systemId)} — a pure function of stable IDs, never of thread
 * arrival order. Systems that run in parallel therefore draw from independent,
 * reproducible streams; execution order cannot change any stream's sequence.
 *
 * <p><b>regionId is intentionally excluded from the key (§1.6 / 4b.3).</b>
 * Design §1.4 lists the key as {@code (worldSeed, regionId|entityId, tick, systemId)},
 * where the {@code |} is a scope-dependent OR — you use regionId for region-scoped
 * streams or entityId for entity-scoped ones. The current implementation uses only the
 * entity-scoped form. Including regionId in the per-system root would make a stream
 * diverge exactly when an entity migrates to a new region on a split — violating §1.6.
 * <b>Do not add regionId to {@code forSystem}'s seed.</b>
 * Region-scoped streams that key on regionId are forbidden in the deterministic tick
 * path; if you need one, document the split-invariance constraint explicitly.
 *
 * <p>Per-entity child streams: {@link #forEntity(long)} derives a child {@code LatticeRng}
 * from the per-system root, keyed by entity ID, without consuming the root's state.
 * These streams are <em>split-invariant</em>: a region split changes which scheduler runs
 * the entity but not the stream's seed, provided the new scheduler's tick count is
 * initialized to the source region's tick count (see {@link PhaseScheduler#setTickCount}).
 * {@link io.github.mainulf.lattice.ecs.RegionCoordinator#splitRegion} does this automatically.
 *
 * <p>Dev-mode detector: {@link #IN_SYSTEM_THREAD} is set by the scheduler while any
 * system is executing. Call {@link #assertNotInSystemThread()} at the entry of any
 * shared-state generator access (e.g. the vanilla {@code Level.random}) to surface
 * violations as hard errors — the C2ME / UWRAD pattern (§2.6).
 */
public final class LatticeRng {

    /** Set to {@code true} by the scheduler while a system body is executing on this thread. */
    static final ThreadLocal<Boolean> IN_SYSTEM_THREAD = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final long TICK_MIX      = 0x517cc1b727220a95L;
    private static final long SYSTEM_MIX    = 0x9e3779b97f4a7c15L;
    private static final long ENTITY_MIX    = 0x6c62272e07bb0142L;

    private final long fixedSeed;
    private final SplittableRandom root;

    private LatticeRng(long seed) {
        this.fixedSeed = seed;
        this.root      = new SplittableRandom(seed);
    }

    /**
     * Derive the per-system RNG from {@code (worldSeed, tick, systemId)}.
     * Called by the scheduler once per system execution.
     */
    static LatticeRng forSystem(long worldSeed, long tick, String systemId) {
        long seed = worldSeed
            ^ (tick    * TICK_MIX)
            ^ ((long) systemId.hashCode() * SYSTEM_MIX);
        return new LatticeRng(seed);
    }

    /**
     * Derive a child stream keyed to {@code entityId}. Pure function of this stream's
     * seed and the entity ID — order-independent, safe to call multiple times for
     * the same entity to obtain the same child stream.
     *
     * <p>Note: {@code + ENTITY_MIX} ensures entity 0 yields a seed distinct from the root
     * (otherwise {@code 0 * ENTITY_MIX == 0} would leave the XOR unchanged).
     */
    public LatticeRng forEntity(long entityId) {
        return new LatticeRng(fixedSeed ^ (entityId * ENTITY_MIX + ENTITY_MIX));
    }

    /** The underlying {@link SplittableRandom} for direct draw calls. */
    public SplittableRandom random() {
        return root;
    }

    /**
     * Assert that the current thread is not inside a Lattice system execution.
     * Wire this into any access to a shared mutable generator to surface violations early.
     * No-op in production builds where the flag is never set.
     */
    public static void assertNotInSystemThread() {
        if (Boolean.TRUE.equals(IN_SYSTEM_THREAD.get())) {
            throw new IllegalStateException(
                "Shared RNG accessed from a Lattice system thread. " +
                "Use view.rng() for a deterministic per-system stream (§1.4).");
        }
    }

    /** Returns {@code true} while executing inside a Lattice system on this thread. */
    public static boolean isInSystemThread() {
        return Boolean.TRUE.equals(IN_SYSTEM_THREAD.get());
    }
}
