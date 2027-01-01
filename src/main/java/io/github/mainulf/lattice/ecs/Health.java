package io.github.mainulf.lattice.ecs;

/**
 * A living entity's health (§3 entity API), mirrored from MC each tick. A mod system that writes
 * it changes the entity's health after the regional step (never a player's).
 */
public record Health(float value, float max) implements Component {}
