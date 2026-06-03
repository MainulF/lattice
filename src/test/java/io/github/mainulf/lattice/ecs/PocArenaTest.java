package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 7 PoC oracle tests.
 *
 * <p>Oracle 8 — arena collision bounce.
 * Oracle 9 — AI + Movement + Collision full pipeline determinism (flat hash).
 * Oracle 10 — partition-invariance: hash(1 region) == hash(N regions). THE THESIS TEST.
 */
class PocArenaTest {

    // ── Oracle 8: ArenaCollisionSystem bounce behaviour ─────────────────────────

    @Test
    void arenaCollision_belowFloor_positionClampedAndVelocityReflected() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(50.0, -5.0, 50.0), new Velocity(0.0, -1.0, 0.0));

        try (PhaseScheduler s = new PhaseScheduler(store)) {
            s.register("arena-collision", new ArenaCollisionSystem(), ArenaCollisionSystem.ACCESS,
                Phase.COLLISION, 50);
            s.tick();
        }

        Position pos = store.get(1L, Position.class);
        Velocity vel = store.get(1L, Velocity.class);

        assertEquals(ArenaCollisionSystem.Y_MIN, pos.y(), 1e-12,
            "Position should be clamped to Y_MIN");
        assertTrue(vel.dy() > 0, "Velocity should be reflected upward after floor collision");
    }

    @Test
    void arenaCollision_beyondCeiling_positionClampedAndVelocityReflected() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(50.0, 210.0, 50.0), new Velocity(0.0, 1.0, 0.0));

        try (PhaseScheduler s = new PhaseScheduler(store)) {
            s.register("arena-collision", new ArenaCollisionSystem(), ArenaCollisionSystem.ACCESS,
                Phase.COLLISION, 50);
            s.tick();
        }

        Position pos = store.get(1L, Position.class);
        Velocity vel = store.get(1L, Velocity.class);

        assertEquals(ArenaCollisionSystem.Y_MAX, pos.y(), 1e-12,
            "Position should be clamped to Y_MAX");
        assertTrue(vel.dy() < 0, "Velocity should be reflected downward after ceiling collision");
    }

    @Test
    void arenaCollision_beyondWestWall_xReflected() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(-2.0, 100.0, 50.0), new Velocity(-0.5, 0.0, 0.0));

        try (PhaseScheduler s = new PhaseScheduler(store)) {
            s.register("arena-collision", new ArenaCollisionSystem(), ArenaCollisionSystem.ACCESS,
                Phase.COLLISION, 50);
            s.tick();
        }

        Position pos = store.get(1L, Position.class);
        Velocity vel = store.get(1L, Velocity.class);

        assertEquals(ArenaCollisionSystem.X_MIN, pos.x(), 1e-12);
        assertTrue(vel.dx() > 0, "vx should be reflected eastward");
    }

    @Test
    void arenaCollision_insideBounds_noChange() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(50.0, 100.0, 50.0), new Velocity(0.1, -0.1, 0.1));

        try (PhaseScheduler s = new PhaseScheduler(store)) {
            s.register("arena-collision", new ArenaCollisionSystem(), ArenaCollisionSystem.ACCESS,
                Phase.COLLISION, 50);
            s.tick();
        }

        // No collision → unchanged
        Position pos = store.get(1L, Position.class);
        Velocity vel = store.get(1L, Velocity.class);
        assertEquals(50.0, pos.x(), 1e-12);
        assertEquals(100.0, pos.y(), 1e-12);
        assertEquals(0.1, vel.dx(), 1e-12);
    }

    @Test
    void arenaCollision_movingAwayFromWall_noReflection() {
        // Entity is outside bounds but moving away — should not double-reflect.
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(-2.0, 100.0, 50.0), new Velocity(0.5, 0.0, 0.0));

        try (PhaseScheduler s = new PhaseScheduler(store)) {
            s.register("arena-collision", new ArenaCollisionSystem(), ArenaCollisionSystem.ACCESS,
                Phase.COLLISION, 50);
            s.tick();
        }

        Velocity vel = store.get(1L, Velocity.class);
        assertEquals(0.5, vel.dx(), 1e-12, "Entity moving away from wall should not be reflected");
    }

    // ── Oracle 9: full pipeline determinism ─────────────────────────────────────

    @Test
    void fullPipeline_hashFlatAcrossCoreCounts() {
        // 400 entities (keeps the test fast while being representative).
        final int N = 400;
        DeterminismHarness.Scenario scene = new DeterminismHarness.Scenario() {
            @Override public ComponentStore buildStore() {
                return PocBenchmark.buildStoreForRegion(0, N);
            }
            @Override public void registerSystems(PhaseScheduler s) {
                PocBenchmark.registerAll(s);
            }
            @Override public int ticks() { return 50; }
            @Override public List<Class<? extends Component>> hashedComponents() {
                return List.of(Position.class, Velocity.class);
            }
        };

        DeterminismHarness.replay(scene)
            .at(1).at(2).at(4).at(8)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    @Test
    void aiWander_hashFlatAcrossCoreCounts() {
        final int N = 400;
        DeterminismHarness.Scenario scene = new DeterminismHarness.Scenario() {
            @Override public ComponentStore buildStore() {
                return PocBenchmark.buildStoreForRegion(0, N);
            }
            @Override public void registerSystems(PhaseScheduler s) {
                s.register("ai-wander", new AiWanderSystem(), AiWanderSystem.ACCESS, Phase.AI, 50);
            }
            @Override public int ticks() { return 50; }
            @Override public List<Class<? extends Component>> hashedComponents() {
                return List.of(Velocity.class);
            }
        };

        DeterminismHarness.replay(scene)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    // ── Oracle 10: partition-invariance (§1.6) ───────────────────────────────────

    /**
     * THE THESIS TEST: hash(1 region, N entities) == hash(K regions, N/K each).
     *
     * <p>Passes if and only if every system is partition-invariant — no entity reads
     * a neighbour's state. Fails immediately if AiWanderSystem, MovementSystem, or
     * ArenaCollisionSystem were to use cross-entity interaction.
     *
     * <p>Folia / MCMT / Bevy cannot provide this guarantee for a general workload.
     * Lattice can, and this test is the proof.
     */
    @Test
    void partitionInvariance_oneRegionEqualsNRegions() {
        final int N = 400, REGIONS = 4, EPR = N / REGIONS;
        final int TICKS = 100;

        // Single-region run
        ComponentStore single = PocBenchmark.buildStoreForRegion(0, N);
        try (PhaseScheduler s = PocBenchmark.newScheduler(single, 1)) {
            for (int t = 0; t < TICKS; t++) s.tick();
        }
        long hashSingle = WorldStateHasher.hash(single, Position.class, Velocity.class);

        // Multi-region run
        ComponentStore[] multi = PocBenchmark.buildMultiStores(REGIONS, EPR);
        try (RegionCoordinator coord = PocBenchmark.buildCoordinator(multi, REGIONS, 1, 1)) {
            for (int t = 0; t < TICKS; t++) coord.tick();
        }
        long hashMulti = WorldStateHasher.hash(List.of(multi), Position.class, Velocity.class);

        assertEquals(hashSingle, hashMulti,
            String.format(
                "Partition-invariance violated (§1.6): " +
                "1-region hash %016x != %d-region hash %016x",
                hashSingle, REGIONS, hashMulti));
    }

    @Test
    void partitionInvariance_withParallelism_stillIdentical() {
        final int N = 400, REGIONS = 4, EPR = N / REGIONS;
        final int TICKS = 50;

        // Single-region, 4 cores
        ComponentStore single = PocBenchmark.buildStoreForRegion(0, N);
        try (PhaseScheduler s = PocBenchmark.newScheduler(single, 4)) {
            for (int t = 0; t < TICKS; t++) s.tick();
        }
        long hashSingle = WorldStateHasher.hash(single, Position.class, Velocity.class);

        // Multi-region, A=4 B=2
        ComponentStore[] multi = PocBenchmark.buildMultiStores(REGIONS, EPR);
        try (RegionCoordinator coord = PocBenchmark.buildCoordinator(multi, REGIONS, 4, 2)) {
            for (int t = 0; t < TICKS; t++) coord.tick();
        }
        long hashMulti = WorldStateHasher.hash(List.of(multi), Position.class, Velocity.class);

        assertEquals(hashSingle, hashMulti,
            "Partition-invariance must hold under full A+B parallelism");
    }
}
