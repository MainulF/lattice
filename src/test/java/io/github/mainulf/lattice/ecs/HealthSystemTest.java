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
 *   <li>Cactus damage (1 HP) when {@link CactusContact#value()} is {@code true}.
 * </ul>
 */
class HealthSystemTest {

    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        // FluidStatus, BombDamage, CactusContact are declared reads — all entities must carry them
        // so multi-core pre-filtering (ChunkedView) includes them.
        // Entity 1: on fire, damage tick (40 % 20 == 0) — must decrement health
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
        // Entity 2: on fire, no damage tick (39 % 20 != 0) — health unchanged
        store.spawn(2L, new FireTicks(39), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
        // Entity 3: not on fire — health unchanged
        store.spawn(3L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
        // Entity 4: fire tick + in lava — lava damage (4 HP) takes priority over fire damage (§2.7)
        store.spawn(4L, new FireTicks(40), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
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
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));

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
        store.spawn(1L, new FireTicks(0), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
        // Entity 2: dry land, not on fire — health unchanged
        store.spawn(2L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
        // Entity 3: in lava with low health — health goes to -1 (destroyed in applyToMC)
        store.spawn(3L, new FireTicks(0), new FluidStatus(FluidStatus.LAVA), new ItemHealth(3), new BombDamage(0), new CactusContact(false));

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
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5), new BombDamage(0), new CactusContact(false));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(1, store.get(1L, ItemHealth.class).value(),
            "in lava + fire %20 tick: lava damage (4 HP) takes priority, health = 5-4 = 1");
    }

    /**
     * Explosion damage oracle (§2.8): an item caught in a blast loses {@code (int) blastDamage}
     * HP, mirroring vanilla {@code ItemEntity.hurtServer(explosion, dmg)} → {@code health -= (int)dmg}.
     */
    @Test
    void healthSystem_bombDamage_oneTick() {
        ComponentStore store = new ComponentStore();
        // Entity 1: caught in a blast (6 HP) on dry land, not on fire — loses 6 HP → -1 (destroyed)
        store.spawn(1L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5),
            new BombDamage(6), new CactusContact(false));
        // Entity 2: no BombDamage component at all — health unchanged
        store.spawn(2L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5));
        // Entity 3: small blast (3 HP) — 5 - 3 = 2, survives
        store.spawn(3L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5),
            new BombDamage(3), new CactusContact(false));
        // Entity 4: BombDamage(0) — explicit no-op, health unchanged
        store.spawn(4L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5),
            new BombDamage(0), new CactusContact(false));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(-1, store.get(1L, ItemHealth.class).value(),
            "blast 6 HP: 5 - 6 = -1 (destroyed in applyToMC)");
        assertEquals(5, store.get(2L, ItemHealth.class).value(),
            "no BombDamage component: health unchanged");
        assertEquals(2, store.get(3L, ItemHealth.class).value(),
            "blast 3 HP: 5 - 3 = 2 (survives)");
        assertEquals(5, store.get(4L, ItemHealth.class).value(),
            "BombDamage(0): no-op, health unchanged");
    }

    /**
     * Additive-damage oracle (§2.8): explosion damage stacks with lava/fire damage in the same
     * tick, matching vanilla where each {@code hurtServer} call subtracts independently.
     */
    @Test
    void healthSystem_bombDamage_stacksWithLavaAndFire() {
        ComponentStore store = new ComponentStore();
        // In lava (4 HP) AND caught in a blast (3 HP) → 10 - 4 - 3 = 3
        store.spawn(1L, new FireTicks(0), new FluidStatus(FluidStatus.LAVA), new ItemHealth(10),
            new BombDamage(3), new CactusContact(false));
        // On fire at a %20 tick (1 HP) AND caught in a blast (2 HP) → 10 - 1 - 2 = 7
        store.spawn(2L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(10),
            new BombDamage(2), new CactusContact(false));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(3, store.get(1L, ItemHealth.class).value(),
            "lava (4) + blast (3): 10 - 4 - 3 = 3");
        assertEquals(7, store.get(2L, ItemHealth.class).value(),
            "fire (1) + blast (2): 10 - 1 - 2 = 7");
    }

    /**
     * Cactus damage oracle (§2.9): an item inside a cactus block loses 1 HP per tick,
     * mirroring vanilla {@code CactusBlock.entityInside()} → {@code entity.hurt(cactus, 1.0F)}.
     *
     * <p>Fail-first: without the cactus branch in {@link HealthSystem}, entity 1's health stays
     * at 5 — the decrement assertion fails for exactly that behavioral reason.
     */
    @Test
    void healthSystem_cactusDamage_oneTick() {
        ComponentStore store = new ComponentStore();
        // Entity 1: inside cactus — loses 1 HP
        store.spawn(1L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5),
            new BombDamage(0), new CactusContact(true));
        // Entity 2: not in cactus — health unchanged
        store.spawn(2L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(5),
            new BombDamage(0), new CactusContact(false));
        // Entity 3: in cactus with 1 HP — destroyed (health → 0)
        store.spawn(3L, new FireTicks(0), new FluidStatus(FluidStatus.NONE), new ItemHealth(1),
            new BombDamage(0), new CactusContact(true));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(4, store.get(1L, ItemHealth.class).value(),
            "in cactus: 5 - 1 = 4 HP");
        assertEquals(5, store.get(2L, ItemHealth.class).value(),
            "not in cactus: health unchanged");
        assertEquals(0, store.get(3L, ItemHealth.class).value(),
            "in cactus with 1 HP: 1 - 1 = 0 (destroyed in applyToMC)");
    }

    /**
     * Cactus + fire stack oracle (§2.9): cactus damage (1 HP) is independent of fire/lava
     * damage, stacking in the same tick.
     */
    @Test
    void healthSystem_cactusDamage_stacksWithFireAndLava() {
        ComponentStore store = new ComponentStore();
        // In cactus (1 HP) AND on fire at %20 tick (1 HP) → 10 - 1 - 1 = 8
        store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(10),
            new BombDamage(0), new CactusContact(true));
        // In cactus (1 HP) AND in lava (4 HP) → 10 - 4 - 1 = 5
        store.spawn(2L, new FireTicks(0), new FluidStatus(FluidStatus.LAVA), new ItemHealth(10),
            new BombDamage(0), new CactusContact(true));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("health", new HealthSystem(), HealthSystem.ACCESS, Phase.INPUT, 0);
            scheduler.tick();
        }

        assertEquals(8, store.get(1L, ItemHealth.class).value(),
            "cactus (1) + fire (1): 10 - 1 - 1 = 8");
        assertEquals(5, store.get(2L, ItemHealth.class).value(),
            "cactus (1) + lava (4): 10 - 4 - 1 = 5");
    }

    /** Determinism oracle: fire-damage and lava-damage are hash-flat at 1, 2, and 4 scheduler cores. */
    @Test
    void healthSystem_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() {
                ComponentStore store = new ComponentStore();
                // Mix of fire damage, lava damage, explosion damage, cactus damage, and no-damage.
                store.spawn(1L, new FireTicks(40), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
                store.spawn(2L, new FireTicks(0),  new FluidStatus(FluidStatus.LAVA), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
                store.spawn(3L, new FireTicks(39), new FluidStatus(FluidStatus.NONE), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
                store.spawn(4L, new FireTicks(40), new FluidStatus(FluidStatus.LAVA), new ItemHealth(5), new BombDamage(0), new CactusContact(false));
                // Entity 5: caught in a blast every tick (§2.8)
                store.spawn(5L, new FireTicks(0),  new FluidStatus(FluidStatus.NONE), new ItemHealth(100),
                    new BombDamage(2), new CactusContact(false));
                // Entity 6: lava + blast each tick
                store.spawn(6L, new FireTicks(0),  new FluidStatus(FluidStatus.LAVA), new ItemHealth(100),
                    new BombDamage(3), new CactusContact(false));
                // Entity 7: in cactus every tick (§2.9)
                store.spawn(7L, new FireTicks(0),  new FluidStatus(FluidStatus.NONE), new ItemHealth(100),
                    new BombDamage(0), new CactusContact(true));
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
