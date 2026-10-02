package io.github.mainulf.lattice.ecs;

/**
 * A falling-block scheduled tick Lattice owns outright (§2.5 sub-track D): staged by the host
 * from the {@code FallingBlock} patch (vanilla's own {@code LevelTicks} registration is
 * suppressed under the carve flag — see that patch's javadoc), drained by
 * {@link FallingBlockFxSystem}.
 *
 * <p>Mutable (not a record) because {@link #remainingDelay} is decremented in place by the
 * owning region's {@link FallingBlockFxSystem#run} each tick — single-owner, not thread-safe:
 * only that region's scheduler thread touches it during {@code coordinator.tick()}, and only
 * the host (via {@code LatticeServer.stageFallingBlockSchedule}) touches it before the tick
 * starts, on the GlobalTickThread. The two never overlap.
 */
public final class PendingFall {
    public final int x;
    public final int y;
    public final int z;
    public final int sourceStateId;
    public int remainingDelay;
    /**
     * World-global schedule order (vanilla's {@code subTickOrder}): falls due on the same tick in
     * different regions are applied in this order, never in region-index order.
     */
    public final long seq;

    public PendingFall(int x, int y, int z, int sourceStateId, int remainingDelay) {
        this(x, y, z, sourceStateId, remainingDelay, 0L);
    }

    public PendingFall(int x, int y, int z, int sourceStateId, int remainingDelay, long seq) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.sourceStateId = sourceStateId;
        this.remainingDelay = remainingDelay;
        this.seq = seq;
    }
}
