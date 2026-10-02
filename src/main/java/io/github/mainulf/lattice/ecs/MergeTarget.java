package io.github.mainulf.lattice.ecs;

/**
 * Vanilla's {@code ItemEntity.target} (the only player allowed to pick the item up), as the two
 * halves of its UUID. Absent when vanilla's target is {@code null}. Items merge only when their
 * targets are equal — both absent, or the same UUID — matching {@code mergeWithNeighbours}'
 * {@code Objects.equals(this.target, other.target)}.
 */
public record MergeTarget(long mostSig, long leastSig) implements Component {}
