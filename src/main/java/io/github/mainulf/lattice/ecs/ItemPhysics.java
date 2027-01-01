package io.github.mainulf.lattice.ecs;

/** Movement ownership for this item. Once vanilla takes over, retain its collision state. */
public record ItemPhysics(boolean vanilla) implements Component {
    public ItemPhysics() { this(false); }

    /** A column height only models open, level ground across the entire swept item box. */
    public static boolean flatPath(BlockSource blocks, double y, double minX, double minZ,
                                   double maxX, double maxZ) {
        // Bound the probe even for extreme velocities supplied by mods.
        if (!(maxX >= minX && maxZ >= minZ && maxX - minX <= 4 && maxZ - minZ <= 4)
                || minX < -30000000 || minZ < -30000000 || maxX > 30000000 || maxZ > 30000000) return false;
        int x0 = (int) Math.floor(minX), z0 = (int) Math.floor(minZ);
        int floor = blocks.surfaceHeight(x0, z0);
        if (y < floor) return false;
        for (int x = x0; x <= maxX; x++) {
            for (int z = z0; z <= maxZ; z++) {
                if (blocks.surfaceHeight(x, z) != floor) return false;
            }
        }
        return true;
    }
}
