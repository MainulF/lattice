package io.github.mainulf.lattice.ecs;

/**
 * Marker staged by {@link LifetimeSystem} when an entity's age reaches its lifetime limit.
 * {@link io.github.mainulf.lattice.LatticeServer#applyToMC} reads this tag and calls
 * {@code Entity.discard()} on the corresponding MC entity, then kills the ECS entry.
 */
public record Despawn() implements Component {}
