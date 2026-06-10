package io.github.mainulf.lattice.ecs;

/**
 * A resolved block-state write drained from a {@link PhaseScheduler} after a tick (§2.1).
 *
 * <p>The public, host-facing shape of a {@link Commit#setBlock} call: just the target
 * {@link BlockPos} and the opaque {@code blockStateId}. The scheduler-internal
 * {@code (systemId, priority)} keys used to order writes are not exposed — by the time a
 * {@code BlockWrite} is handed back, the list is already in deterministic apply order and
 * the host only needs to translate the opaque ID to a real block state and write it.
 *
 * <p>The {@code blockStateId} is opaque (same space as {@link BlockSource#blockStateId}):
 * the host maps it back to its block-state type; nothing in the {@code ecs} package interprets it.
 */
public record BlockWrite(BlockPos pos, int blockStateId) {}
