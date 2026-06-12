package io.github.mainulf.lattice.ecs;

/**
 * Carved block-copy system for the §2.1 block-write replayDiff gate (Option B).
 *
 * <p>At a configurable trigger tick, reads the opaque block-state ID from {@code srcPos}
 * via {@link View#blocks()} and stages {@link Commit#setBlock}({@code tgtPos}, stateId).
 * The write fires exactly once (on the trigger tick); ticks before and after produce no
 * block writes from this system.
 *
 * <p>MC-free: only kernel API ({@link View}, {@link BlockSource}, {@link Commit#setBlock}).
 * Registered by {@link io.github.mainulf.lattice.LatticeServer} when
 * {@code BLOCK_WRITE_CARVED=true}.
 *
 * <p>ACCESS declares no component reads or writes — this system reads block data only via
 * {@link View#blocks()} (not ECS components) and outputs only a block write (not a component
 * write), so it is conflict-free with any system in the same phase.
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 10)
public final class BlockCopySystem implements LatticeSystem {

    /**
     * Opaque access — runs exactly once per tick on the caller thread, never chunked.
     * This system fires at a specific tick count using an instance counter; the opaque
     * sentinel guarantees that {@link #run} is called exactly once per {@code tick()},
     * making the counter single-threaded and deterministically correct even when the
     * scheduler runs other systems in parallel.
     */
    public static final Access ACCESS = Access.OPAQUE;

    private final BlockPos srcPos;
    private final BlockPos tgtPos;
    private final long triggerTick;

    /**
     * @param srcPos      block position to read the state ID from (via {@link BlockSource})
     * @param tgtPos      block position to write the copied state ID to
     * @param triggerTick 1-based tick count at which the copy fires (1 = first tick)
     */
    public BlockCopySystem(BlockPos srcPos, BlockPos tgtPos, long triggerTick) {
        if (srcPos == null) throw new IllegalArgumentException("srcPos must not be null");
        if (tgtPos == null) throw new IllegalArgumentException("tgtPos must not be null");
        if (triggerTick < 1) throw new IllegalArgumentException("triggerTick must be >= 1, got " + triggerTick);
        this.srcPos      = srcPos;
        this.tgtPos      = tgtPos;
        this.triggerTick = triggerTick;
    }

    /** Convenience constructor with default trigger tick of 5 (the carved scenario default). */
    public BlockCopySystem(BlockPos srcPos, BlockPos tgtPos) {
        this(srcPos, tgtPos, 5L);
    }

    @Override
    public void run(View view, Commit commit) {
        currentTick++;
        if (currentTick != triggerTick) return;

        int stateId = view.blocks().blockStateId(srcPos.x(), srcPos.y(), srcPos.z());
        commit.setBlock(tgtPos, stateId);
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    /**
     * Mutable tick counter. Incremented on every {@link #run} call. Since ACCESS is
     * empty (no entity types declared), the scheduler dispatches this system exactly once
     * per tick on the caller thread (serial path — zero matching entities means no parallel
     * chunking). The counter is therefore driven single-threaded and needs no synchronisation.
     */
    private long currentTick = 0L;
}
