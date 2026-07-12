package io.github.mainulf.lattice.ecs;

/**
 * Marker staged by {@link MergeSystem} when an entity's stack was fully absorbed by a merge
 * partner this tick. {@code LatticeServer.applyToMC} reads this tag, discards the corresponding
 * MC entity, and kills the ECS entry — mirroring {@link Despawn}'s role for {@link LifetimeSystem}.
 */
public record MergeDissolved() implements Component {}
