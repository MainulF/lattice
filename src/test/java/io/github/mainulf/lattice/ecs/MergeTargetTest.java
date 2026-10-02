package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Vanilla merges two items only when {@code Objects.equals(this.target, other.target)}. */
class MergeTargetTest {

    private static boolean merged(MergeTarget a, MergeTarget b) {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0), new StackCount(1), new MaxStackSize(64), new ItemKey(42L));
        store.spawn(2L, new Position(0.3, 0, 0), new StackCount(1), new MaxStackSize(64), new ItemKey(42L));
        if (a != null) store.set(1L, a);
        if (b != null) store.set(2L, b);
        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(new Region(0L, store, new PhaseScheduler(store)));
            coord.setMergeResolver(new MergeSystem());
            coord.tick();
        }
        return store.has(1L, MergeDissolved.class) || store.has(2L, MergeDissolved.class);
    }

    @Test
    void itemsMergeOnlyWithEqualTargets() {
        MergeTarget p = new MergeTarget(1, 1), q = new MergeTarget(2, 2);
        assertTrue(merged(null, null), "no target on either side");
        assertTrue(merged(p, new MergeTarget(1, 1)), "same target");
        assertFalse(merged(p, q), "different targets");
        assertFalse(merged(p, null), "target vs none");
        assertFalse(merged(null, q), "none vs target");
    }
}
