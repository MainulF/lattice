package io.github.mainulf.lattice.ecs;

/** Block-space position component used by block-update sources (Phase 6). */
public record BlockPos(int x, int y, int z) implements Component, Comparable<BlockPos> {
    @Override
    public int compareTo(BlockPos o) {
        int c = Integer.compare(x, o.x);
        if (c != 0) return c;
        c = Integer.compare(y, o.y);
        if (c != 0) return c;
        return Integer.compare(z, o.z);
    }
}
