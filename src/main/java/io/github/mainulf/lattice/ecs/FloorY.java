package io.github.mainulf.lattice.ecs;

/**
 * Y coordinate of the solid surface immediately below this entity (the block top).
 * Synced from {@code Level.getHeight(WORLD_SURFACE, x, z)} before each ECS tick.
 * Used by {@link LiveMovementSystem} for floor collision detection.
 */
public record FloorY(double value) implements Component {}
