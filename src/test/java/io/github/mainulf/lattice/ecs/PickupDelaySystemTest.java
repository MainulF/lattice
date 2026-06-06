package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for {@link PickupDelaySystem} (4b.0 method).
 *
 * <p>Discriminating scenario: four entities with distinct pickup states. Without
 * {@link PickupDelaySystem} no entity's delay changes — the decrement assertions fail
 * for exactly that behavioral reason.
 *
 * <p>Vanilla invariants verified:
 * <ul>
 *   <li>Finite delay decrements by exactly 1 per tick.
 *   <li>Delay {@code 0} is a floor: never goes negative.
 *   <li>{@link PickupDelay#INFINITE} (32767) is never decremented.
 *   <li>Floor held after multiple ticks (no underflow).
 * </ul>
 */
class PickupDelaySystemTest {

    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new PickupDelay(3));                    // normal countdown
        store.spawn(2L, new PickupDelay(1));                    // one tick from zero
        store.spawn(3L, new PickupDelay(0));                    // already zero — must stay
        store.spawn(4L, new PickupDelay(PickupDelay.INFINITE)); // INFINITE — must never change
        return store;
    }

    /**
     * Golden-value oracle: one tick of PickupDelaySystem.
     *
     * <p>Fail-first: without the system entity 1 stays at 3, entity 2 stays at 1 — both
     * decrement assertions would fail for exactly that behavioral reason.
     */
    @Test
    void pickupDelay_decrementsOneTick() {
        ComponentStore store = buildStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("pickup-delay", new PickupDelaySystem(),
                PickupDelaySystem.ACCESS, Phase.AI, 0);
            scheduler.tick();
        }
        assertEquals(2, store.get(1L, PickupDelay.class).value(),
            "delay 3 must decrement to 2 after one tick");
        assertEquals(0, store.get(2L, PickupDelay.class).value(),
            "delay 1 must decrement to 0 after one tick");
        assertEquals(0, store.get(3L, PickupDelay.class).value(),
            "delay 0 must remain 0 — floor invariant");
        assertEquals(PickupDelay.INFINITE, store.get(4L, PickupDelay.class).value(),
            "INFINITE delay must never change");
    }

    /**
     * Floor invariant: entity at delay=1 reaches 0 on tick 1 and stays at 0 on tick 2.
     * Fail-first: without the floor guard, a naive decrement would produce -1.
     */
    @Test
    void pickupDelay_doesNotGoBelowZero() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new PickupDelay(1));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("pickup-delay", new PickupDelaySystem(),
                PickupDelaySystem.ACCESS, Phase.AI, 0);
            scheduler.tick(); // 1 → 0
            scheduler.tick(); // must stay 0
        }
        assertEquals(0, store.get(1L, PickupDelay.class).value(),
            "delay must not go below 0 — floor invariant after two ticks");
    }

    /** Determinism oracle: pickup-delay countdown is hash-flat at 1, 2, and 4 scheduler cores. */
    @Test
    void pickupDelay_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() { return PickupDelaySystemTest.buildStore(); }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("pickup-delay", new PickupDelaySystem(),
                    PickupDelaySystem.ACCESS, Phase.AI, 0);
            }

            @Override
            public int ticks() { return 10; }

            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(PickupDelay.class);
            }
        };

        DeterminismHarness.replay(scenario)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }
}
