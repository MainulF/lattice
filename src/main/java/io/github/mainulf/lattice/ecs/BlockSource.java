package io.github.mainulf.lattice.ecs;

/**
 * Kernel-level read-only view of block data for one tick.
 *
 * <p>Stays in the {@code ecs} package so {@link View} can reference it without pulling
 * MC types into the kernel. Implementations live in the root package and may use
 * MC structures ({@code LevelChunkSection}, {@code BlockState}), but this interface
 * is MC-free and unit-testable.
 *
 * <p>{@link #NONE} is the safe default — returns sea-level (y=0) height and default
 * grass friction (0.6f) — used by schedulers not wired to a real block source.
 */
public interface BlockSource {

    /** WORLD_SURFACE height at the given block column (matches {@code Level.getHeight}). */
    int surfaceHeight(int blockX, int blockZ);

    /**
     * Horizontal friction of the block below the given world position.
     * Mirrors the carved path: block at {@code (blockX, blockY, blockZ)} where
     * {@code blockY = floor(pos.y - 0.500001)}.
     */
    float frictionBelow(int blockX, int blockY, int blockZ);

    /** Null-safe default: height=0, friction=0.6 (grass/stone default). */
    BlockSource NONE = new BlockSource() {
        @Override public int   surfaceHeight(int x, int z)            { return 0; }
        @Override public float frictionBelow(int x, int y, int z)     { return 0.6f; }
    };
}
