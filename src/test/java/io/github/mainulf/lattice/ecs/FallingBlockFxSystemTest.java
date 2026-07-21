package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Discriminating unit test for {@link FallingBlockFxSystem} (4b.0 method).
 *
 * <p>Drives the system directly through a {@link PhaseScheduler}, using a fake
 * {@link BlockSource} so eligibility ("is the position below air") is controllable without an
 * MC bootstrap. Verifies the delay countdown fires on exactly the right tick and that
 * eligibility is re-checked at fire time (not just captured once at schedule time).
 */
class FallingBlockFxSystemTest {

    private static final int AIR = 0;
    private static final int SOLID = 7;

    private static BlockSource fakeWorld(int belowStateId) {
        return new BlockSource() {
            @Override public int   surfaceHeight(int x, int z)          { return 0; }
            @Override public float frictionBelow(int x, int y, int z)   { return 0.6f; }
            @Override public int   blockStateId(int bx, int by, int bz) { return belowStateId; }
        };
    }

    @Test
    void doesNotResolveBeforeDelayElapses() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        List<PendingFall> pending = new ArrayList<>();
        List<ResolvedFall> resolved = new ArrayList<>();
        pending.add(new PendingFall(1, 64, 1, 42, 3));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(fakeWorld(AIR));
            scheduler.register("falling-block-fx", new FallingBlockFxSystem(pending, resolved),
                FallingBlockFxSystem.ACCESS, Phase.BLOCK_FX, 10);

            scheduler.tick();
            assertTrue(resolved.isEmpty(), "must not resolve before the delay elapses");
            scheduler.tick();
            assertTrue(resolved.isEmpty(), "must not resolve before the delay elapses");
        }
    }

    @Test
    void resolvesExactlyWhenDelayReachesZero_andBelowIsAir() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        List<PendingFall> pending = new ArrayList<>();
        List<ResolvedFall> resolved = new ArrayList<>();
        pending.add(new PendingFall(5, 64, 9, 42, 2));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(fakeWorld(AIR));
            scheduler.register("falling-block-fx", new FallingBlockFxSystem(pending, resolved),
                FallingBlockFxSystem.ACCESS, Phase.BLOCK_FX, 10);

            scheduler.tick(); // remainingDelay: 2 -> 1
            assertTrue(resolved.isEmpty());
            scheduler.tick(); // remainingDelay: 1 -> 0 -> fires

            assertEquals(1, resolved.size(), "expected exactly one resolved fall");
            ResolvedFall r = resolved.get(0);
            assertEquals(5, r.x());
            assertEquals(64, r.y());
            assertEquals(9, r.z());
            assertEquals(42, r.sourceStateId());
            assertTrue(pending.isEmpty(), "the entry must be removed from pending once it fires");
        }
    }

    @Test
    void doesNotResolve_whenBelowIsNotAir_andDropsTheEntry() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        List<PendingFall> pending = new ArrayList<>();
        List<ResolvedFall> resolved = new ArrayList<>();
        pending.add(new PendingFall(2, 64, 2, 42, 1));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(fakeWorld(SOLID));
            scheduler.register("falling-block-fx", new FallingBlockFxSystem(pending, resolved),
                FallingBlockFxSystem.ACCESS, Phase.BLOCK_FX, 10);

            scheduler.tick(); // remainingDelay: 1 -> 0 -> due, but ineligible (not air below)

            assertTrue(resolved.isEmpty(), "must not resolve when the position below is not air");
            assertTrue(pending.isEmpty(),
                "vanilla does not re-schedule a failed FallingBlock check -- the entry is dropped, not retried");
        }
    }

    @Test
    void cascadesWithinTheSameTick_whenAnEarlierEntryVacatesALaterEntrysBelowPosition() {
        // Two stacked falling blocks, both due on the same tick: bottom at (5,64,9) checks below
        // at y=63 (open air); top at (5,65,9) checks below at y=64 -- the bottom block's own
        // position, still SOLID in the frozen snapshot. Vanilla's live mid-tick re-read lets the
        // top block see the bottom's vacated position within the same drain; this test is the
        // 4b.0 discriminator for that same-tick cascade (see DECISIONS.md, session 60/61).
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        List<PendingFall> pending = new ArrayList<>();
        List<ResolvedFall> resolved = new ArrayList<>();
        pending.add(new PendingFall(5, 64, 9, 42, 1));  // bottom
        pending.add(new PendingFall(5, 65, 9, 42, 1));  // top

        BlockSource stackWorld = new BlockSource() {
            @Override public int surfaceHeight(int x, int z) { return 0; }
            @Override public float frictionBelow(int x, int y, int z) { return 0.6f; }
            @Override public int blockStateId(int bx, int by, int bz) {
                if (bx == 5 && bz == 9 && by == 63) return AIR;   // below the bottom block
                if (bx == 5 && bz == 9 && by == 64) return SOLID; // below the top block == bottom's own position
                return SOLID;
            }
        };

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(stackWorld);
            scheduler.register("falling-block-fx", new FallingBlockFxSystem(pending, resolved),
                FallingBlockFxSystem.ACCESS, Phase.BLOCK_FX, 10);

            scheduler.tick(); // both due this tick

            assertEquals(2, resolved.size(),
                "both blocks must resolve the same tick -- the top block's below position was "
                    + "vacated by the bottom block's own resolution earlier in this same pass");
            assertEquals(64, resolved.get(0).y());
            assertEquals(65, resolved.get(1).y());
            assertTrue(pending.isEmpty());
        }
    }

    @Test
    void accessIsOpaque() {
        assertTrue(FallingBlockFxSystem.ACCESS.isOpaque(),
            "FallingBlockFxSystem must use OPAQUE access -- pending/resolved are position-keyed host state, not ECS components");
    }
}
