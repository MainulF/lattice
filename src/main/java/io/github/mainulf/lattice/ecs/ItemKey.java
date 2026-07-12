package io.github.mainulf.lattice.ecs;

/**
 * Opaque item-identity key for {@link MergeSystem}: two entities with equal {@code key} are
 * the same item type with the same data components, mirroring vanilla
 * {@code ItemStack.isSameItemSameComponents}. Computed once per entity by the MC-aware host
 * (item registry id combined with a components hash) and treated as opaque here — the same
 * pattern as {@code BlockSource#blockStateId} (§2.1).
 *
 * <p><b>Honest scope:</b> collisions are possible in principle (it is a hash, not a stable
 * dense id); acceptable because the key is only ever compared for equality within a single
 * tick's merge resolution, never persisted or compared across ticks.
 */
public record ItemKey(long key) implements Component {}
