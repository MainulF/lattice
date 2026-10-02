package io.github.mainulf.lattice.ecs;

/**
 * Global, read-only block-state view for {@link FluidTickResolver}: composes every region's
 * owned snapshot, routed by chunk ownership. Unlike {@link BlockSource}, which reads an
 * uncaptured position as air, this view says so explicitly — water flowing into "air" that is
 * really an uncaptured chunk would be a silent wrong answer, so the resolver treats
 * {@link #UNCAPTURED} as unmodelled and hands the component back to vanilla instead.
 */
@FunctionalInterface
public interface FluidBlockView {

    /** Returned for a position whose chunk no region snapshot has captured. */
    int UNCAPTURED = -1;

    /** Opaque block-state ID at the position, or {@link #UNCAPTURED}. */
    int stateAt(int x, int y, int z);
}
