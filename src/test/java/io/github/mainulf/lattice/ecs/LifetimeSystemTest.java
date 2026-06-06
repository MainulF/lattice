package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for {@link LifetimeSystem} (4b.0 method).
 *
 * <p>Discriminating scenario: three entities with different ages. Without {@link LifetimeSystem}
 * no entity ever receives {@link Despawn} and all ages remain frozen — the golden-value
 * assertions on the near-expiry entity would fail for exactly that behavioral reason.
 *
 * <p>Vanilla invariants preserved:
 * <ul>
 *   <li>age {@code != -32768} guard (INFINITE_LIFETIME): immortal entities are never incremented.
 *   <li>increment-then-check: age 5999 → 6000 → Despawn in the same tick.
 * </ul>
 */
class LifetimeSystemTest {

    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Age(5999));  // one tick from death
        store.spawn(2L, new Age(4000));  // far from death
        store.spawn(3L, new Age(0));     // brand new
        store.spawn(4L, new Age(LifetimeSystem.INFINITE_LIFETIME)); // immortal
        return store;
    }

    /**
     * Golden-value oracle: entity at age 5999 is tagged Despawn after one tick; others advance.
     *
     * <p>Fail-first: without LifetimeSystem, entity 1 is never tagged (no Despawn) and entities
     * 2/3 keep their original ages — all three age-equality assertions would fail.
     */
    @Test
    void lifetime_entityDiesAtMaxAge() {
        ComponentStore store = buildStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("lifetime", new LifetimeSystem(),
                LifetimeSystem.ACCESS, Phase.MOVEMENT, 100);
            scheduler.tick();
        }
        // Entity 1: age 5999 → next=6000 → Despawn staged, Age unchanged.
        assertNotNull(store.get(1L, Despawn.class),
            "entity at age 5999 must have Despawn after one tick");
        assertEquals(5999, store.get(1L, Age.class).value(),
            "Age component must not be updated for dying entities");

        // Entity 2: far from death — age incremented, no Despawn.
        assertEquals(4001, store.get(2L, Age.class).value(),
            "entity at age 4000 must advance to 4001");
        assertNull(store.get(2L, Despawn.class),
            "entity at age 4000 must not be tagged Despawn");

        // Entity 3: fresh — age 0 → 1.
        assertEquals(1, store.get(3L, Age.class).value(),
            "entity at age 0 must advance to 1");
        assertNull(store.get(3L, Despawn.class));

        // Entity 4: immortal — age stays at INFINITE_LIFETIME.
        assertEquals(LifetimeSystem.INFINITE_LIFETIME, store.get(4L, Age.class).value(),
            "INFINITE_LIFETIME entity must not be incremented");
        assertNull(store.get(4L, Despawn.class),
            "INFINITE_LIFETIME entity must never receive Despawn");
    }

    /** Determinism oracle: age and despawn are hash-flat across 1, 2, and 4 scheduler cores. */
    @Test
    void lifetime_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() { return LifetimeSystemTest.buildStore(); }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("lifetime", new LifetimeSystem(),
                    LifetimeSystem.ACCESS, Phase.MOVEMENT, 100);
            }

            @Override
            public int ticks() { return 10; }

            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(Age.class, Despawn.class);
            }
        };

        DeterminismHarness.replay(scenario)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    /**
     * Boundary oracle: entity at exactly LIFETIME-1 (5999) gets Despawn on tick 1;
     * entity at LIFETIME-2 (5998) does not — confirm the boundary is >=, not >.
     */
    @Test
    void lifetime_boundaryIsInclusive() {
        ComponentStore store = new ComponentStore();
        store.spawn(10L, new Age(LifetimeSystem.LIFETIME - 1)); // 5999 → 6000
        store.spawn(11L, new Age(LifetimeSystem.LIFETIME - 2)); // 5998 → 5999

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("lifetime", new LifetimeSystem(),
                LifetimeSystem.ACCESS, Phase.MOVEMENT, 100);
            scheduler.tick();
        }

        assertNotNull(store.get(10L, Despawn.class), "age 5999 → 6000: must Despawn");
        assertNull(store.get(11L, Despawn.class),    "age 5998 → 5999: must not Despawn yet");
        assertEquals(5999, store.get(11L, Age.class).value());
    }
}
