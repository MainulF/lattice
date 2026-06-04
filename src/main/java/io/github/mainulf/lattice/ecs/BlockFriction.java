package io.github.mainulf.lattice.ecs;

/**
 * Friction value of the block below this entity, from {@code Block.getFriction()}.
 * Synced from MC before each ECS tick. Used by {@link LiveMovementSystem} to apply
 * correct horizontal friction when the entity is on the ground.
 */
public record BlockFriction(float value) implements Component {}
