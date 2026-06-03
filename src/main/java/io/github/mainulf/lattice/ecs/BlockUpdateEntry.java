package io.github.mainulf.lattice.ecs;

/**
 * A pending block-update cascade entry: a position (for deterministic position-sorted firing
 * order, §2.5) and an opaque payload delivered to BLOCK_FX systems as their cascade inbox.
 *
 * <p>Entries are produced by {@link Commit#enqueueBlockUpdate} and consumed by the cascade
 * loop in {@link PhaseScheduler}. BLOCK_FX systems receive a sorted list of
 * {@code BlockUpdateEntry} objects via {@link View#inbox()} during cascade sub-phases.
 */
public record BlockUpdateEntry(BlockPos pos, Object payload) {}
