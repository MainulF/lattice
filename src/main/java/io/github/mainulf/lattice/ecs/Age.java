package io.github.mainulf.lattice.ecs;

/** Current age (in ticks) of an entity. Used by {@link LifetimeSystem}. */
public record Age(int value) implements Component {}
