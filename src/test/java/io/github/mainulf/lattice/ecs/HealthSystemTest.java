package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for {@link HealthSystem} (4b.0 method).
 *
 * <p>Discriminating scenario: entities on fire with health intact. Without
 * {@link HealthSystem} health never changes — the decrement assertions fail for
 * exactly that behavioral reason.
 *
 * <p>Vanilla invariants verified:
 * <ul>
 *   <li>Fire damage (1 HP) applied when {@code FireTicks > 0} and {@code FireTicks % 20 == 0}.
 *   <li>No damage when {@code FireTicks % 20 != 0}.
 *   <li>No damage when entity is in lava ({@link FluidStatus#LAVA}).
 * </ul>
 */
class HealthSystemTest {

    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        // FluidStatus is a declared read — all entities must carry it so multi-core
        // pre-filtering (ChunkedView) includes them. NONE = dry land (default case).
        // Entity 1: on fire, damage tick (40 % 20 == 0) — must decrement health
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
        // Entity 2: on fire, no damage tick (39 % 20 != 0) — health unchanged
        store.spawn(2L, new FireTicks(39), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
        // Entity 3: not on fire — health unchanged
        store.spawn(3L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
        // Entity 4: fire tick + in lava — lava damage (4 HP) takes priority over fire damage (§2.7)
        store.spawn(4L, new FireTicks(40), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5));
        return store;
    }

    /**
     * Golden-value oracle: one tick of HealthSystem.
     *
     * <p>Fail-first: without the system entity 1's health stays at 5 — the
     * decrement assertion fails for exactly that behavioral reason.
     */
    @Test
    void healthSystem_fireDamage_oneTick() {
        ComponentStore store = buildStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(),
                HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }
        assertEquals(4, store.get(1L, ItemHealth.class).value(),
            "FireTicks=40 (40%20==0): health must decrement by 1");
        assertEquals(5, store.get(2L, ItemHealth.class).value(),
            "FireTicks=39 (39%20!=0): health must not change");
        assertEquals(5, store.get(3L, ItemHealth.class).value(),
            "FireTicks=0: not on fire, health must not change");
        assertEquals(1, store.get(4L, ItemHealth.class).value(),
            "In lava with fire ticks: lava damage (4 HP) applied, health = 5-4 = 1 (§2.7)");
    }

    /**
     * Two-damage oracle: FireTicks=40 → damage at tick 1 (40%20==0);
     * then ticks count down to 20, damage again at tick 21 (20%20==0).
     * Requires FireSystem to decrement ticks alongside HealthSystem.
     */
    @Test
    void healthSystem_fireDamage_twoEvents() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(),
                HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.register("fire", new FireSystem(),
                FireSystem.ACCESS, Phase.AI, 1);
            // Tick 1: FireTicks=40, 40%20==0 → damage (INPUT phase); FireSystem decrements 40→39 (AI phase)
            scheduler.tick();
            assertEquals(4, store.get(1L, ItemHealth.class).value(),
                "tick 1: FireTicks=40 → 1 damage");
            assertEquals(39, store.get(1L, FireTicks.class).value(),
                "tick 1: FireTicks must decrement to 39");

            // Ticks 2–20: no damage (ticks 39..21, none divisible by 20)
            for (int t = 2; t <= 20; t++) {
                scheduler.tick();
            }
            assertEquals(4, store.get(1L, ItemHealth.class).value(),
                "ticks 2–20: no fire damage (no multiple of 20 in 39..21)");
            assertEquals(20, store.get(1L, FireTicks.class).value(),
                "after 20 ticks: FireTicks must be 20");

            // Tick 21: FireTicks=20, 20%20==0 → second damage
            scheduler.tick();
            assertEquals(3, store.get(1L, ItemHealth.class).value(),
                "tick 21: FireTicks=20 → second damage");
        }
    }

    /**
     * Lava damage oracle: entities in lava take 4 HP per tick (mirrors vanilla lavaHurt()).
     *
     * <p>Fail-first: without the lava-damage branch in HealthSystem, entity 1's health stays at
     * 5 and entity 3's health stays at 3 — neither decrement assertion holds.
     */
    @Test
    void healthSystem_lavaDamage_oneTick() {
        ComponentStore store = new ComponentStore();
        // Entity 1: in lava, full health — must lose 4 HP
        store.spawn(1L, new FireTicks(0), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5));
        // Entity 2: dry land, not on fire — health unchanged
        store.spawn(2L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
        // Entity 3: in lava with low health — health goes to -1 (destroyed in applyToMC)
        store.spawn(3L, new FireTicks(0), new FluidStatus(FluidStatus.LAVA), new ItemHealth(3));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(1, store.get(1L, ItemHealth.class).value(),
            "in lava: 5 - 4 = 1 HP after one tick");
        assertEquals(5, store.get(2L, ItemHealth.class).value(),
            "dry land, not on fire: health unchanged");
        assertEquals(-1, store.get(3L, ItemHealth.class).value(),
            "in lava with 3 HP: 3 - 4 = -1 (destroyed in applyToMC)");
    }

    /**
     * Lava damage priority oracle: entity in lava with fire ticks takes lava damage (4 HP),
     * not fire damage (1 HP). Vanilla applies only lava damage when in lava.
     */
    @Test
    void healthSystem_lavaDamage_priorityOverFireDamage() {
        ComponentStore store = new ComponentStore();
        // Entity on fire at a %20 tick but also in lava — must take 4 HP (lava), not 1 HP (fire).
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(1, store.get(1L, ItemHealth.class).value(),
            "in lava + fire %20 tick: lava damage (4 HP) takes priority, health = 5-4 = 1");
    }

    /** Determinism oracle: fire-damage and lava-damage are hash-flat at 1, 2, and 4 scheduler cores. */
    @Test
    void healthSystem_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() {
                ComponentStore store = new ComponentStore();
                // Mix of fire damage, lava damage, and no-damage entities
                store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
                store.spawn(2L, new FireTicks(0),  new FluidStatus(FluidStatus.LAVA), new ItemHealth(5));
                store.spawn(3L, new FireTicks(39), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
                store.spawn(4L, new FireTicks(40), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5));
                return store;
            }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("health", new HealthSystem(),
                    HealthSystem.ACCESS, Phase.INPUT, 0);
                scheduler.register("fire", new FireSystem(),
                    FireSystem.ACCESS, Phase.AI, 1);
            }

            @Override
            public int ticks() { return 10; }

            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(ItemHealth.class, FireTicks.class);
            }
        };

        DeterminismHarness.replay(scenario)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }
}
