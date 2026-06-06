package io.github.mainulf.lattice.ecs;

/**
 * Fluid state for an item entity, synced from MC before ECS runs each tick.
 *
 * <p>Captures whether the entity's bounding box intersects fluid above the 0.1-block
 * threshold (matching the vanilla guard: {@code isInWater() && getFluidHeight(WATER) > 0.1}).
 * Synced by {@link io.github.mainulf.lattice.LatticeServer#syncFromMC} when
 * {@link io.github.mainulf.lattice.LatticeServer#MOVEMENT_CARVED} is set.
 *
 * <p>Read by {@link LiveMovementSystem} to choose between fluid physics and dry-land physics.
 * Not declared in {@link LiveMovementSystem#ACCESS} reads because it is never written by an
 * ECS system (only by the MC sync layer) — no ECS-level conflict detection needed.
 */
public record FluidStatus(int kind) implements Component {

    /** No fluid interaction — dry-land gravity + friction applies. */
    public static final int NONE  = 0;
    /** Entity is in water (fluid height > 0.1); underwater movement formula applies. */
    public static final int WATER = 1;
    /** Entity is in lava (fluid height > 0.1); under-lava movement formula applies. */
    public static final int LAVA  = 2;
}
