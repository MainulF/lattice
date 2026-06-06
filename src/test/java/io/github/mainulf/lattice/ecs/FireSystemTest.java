package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for {@link FireSystem} (4b.0 method).
 *
 * <p>Discriminating scenario: entities with distinct fire-tick states. Without
 * {@link FireSystem} no entity's fire ticks change — the decrement assertions
 * fail for exactly that behavioral reason.
 *
 * <p>Vanilla invariants verified:
 * <ul>
 *   <li>Positive fire ticks decrement by exactly 1 per tick.
 *   <li>Value {@code 0} is a floor: never goes negative.
 *   <li>Negative fire ticks (extinguished) are left unchanged.
 * </ul>
 */
class FireSystemTest {

    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new FireTicks(5));   // burning — must count down
        store.spawn(2L, new FireTicks(1));   // one tick from zero
        store.spawn(3L, new FireTicks(0));   // already zero — must stay
        store.spawn(4L, new FireTicks(-20)); // extinguished immune sentinel — must stay
        return store;
    }

    /**
     * Golden-value oracle: one tick of FireSystem.
     *
     * <p>Fail-first: without the system entity 1 stays at 5, entity 2 stays at 1 — both
     * decrement assertions would fail for exactly that behavioral reason.
     */
    @Test
    void fireTicks_decrementsOneTick() {
        ComponentStore store = buildStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("fire", new FireSystem(),
                FireSystem.ACCESS, Phase.AI, 1);
            scheduler.tick();
        }
        assertEquals(4, store.get(1L, FireTicks.class).value(),
            "fireTicks 5 must decrement to 4 after one tick");
        assertEquals(0, store.get(2L, FireTicks.class).value(),
            "fireTicks 1 must decrement to 0 after one tick");
        assertEquals(0, store.get(3L, FireTicks.class).value(),
            "fireTicks 0 must remain 0 — floor invariant");
        assertEquals(-20, store.get(4L, FireTicks.class).value(),
            "negative fireTicks must remain unchanged — no underflow");
    }

    /**
     * Floor invariant: entity at fireTicks=1 reaches 0 on tick 1 and stays at 0 on tick 2.
     * Fail-first: without the floor guard, a naive decrement would produce -1.
     */
    @Test
    void fireTicks_doesNotGoBelowZero() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new FireTicks(1));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("fire", new FireSystem(),
                FireSystem.ACCESS, Phase.AI, 1);
            scheduler.tick(); // 1 → 0
            scheduler.tick(); // must stay 0
        }
        assertEquals(0, store.get(1L, FireTicks.class).value(),
            "fireTicks must not go below 0 — floor invariant after two ticks");
    }

    /** Determinism oracle: fire-tick countdown is hash-flat at 1, 2, and 4 scheduler cores. */
    @Test
    void fireTicks_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() { return FireSystemTest.buildStore(); }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("fire", new FireSystem(),
                    FireSystem.ACCESS, Phase.AI, 1);
            }

            @Override
            public int ticks() { return 10; }

            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(FireTicks.class);
            }
        };

        DeterminismHarness.replay(scenario)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }
}
