package io.github.mainulf.lattice.ecs;

/**
 * A falling-block fire {@link FallingBlockFxSystem} determined is due and still eligible this
 * tick (§2.5 sub-track D). Read by the host after {@code coordinator.tick()} to apply the real
 * vanilla {@code FallingBlockEntity.fall} effect — kept MC-free here so the {@code ecs} package
 * never sees an MC type; {@code sourceStateId} is the opaque palette ID translated back to a
 * {@code BlockState} only by the host. {@code seq} is the {@link PendingFall#seq} it came from.
 */
public record ResolvedFall(int x, int y, int z, int sourceStateId, long seq) {}
