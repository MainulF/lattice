package io.github.mainulf.lattice.ecs;

/**
 * Current item-stack count. Owned by {@link MergeSystem} after the first sync (§2.3-style
 * seed-once authority flip, mirroring {@link Position}/{@link Velocity}) when
 * {@code MERGE_CARVED} is set.
 */
public record StackCount(int count) implements Component {}
