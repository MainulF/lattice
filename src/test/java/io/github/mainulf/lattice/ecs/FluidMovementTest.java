package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for {@link LiveMovementSystem} fluid branches (4b.0 method).
 *
 * <p>Discriminating scenario: entities with {@link FluidStatus#WATER} or
 * {@link FluidStatus#LAVA} must receive the fluid velocity formula instead of gravity.
 * Without the fluid branch, all entities would get {@code vy -= 0.04} (gravity) —
 * the fluid assertions would fail for exactly that behavioral reason.
 *
 * <p>Vanilla fluid velocity formulas (applied BEFORE friction):
 * <ul>
 *   <li>Water: {@code vx *= 0.99, vz *= 0.99, vy += (vy < 0.06 ? 5e-4 : 0)}
 *   <li>Lava:  {@code vx *= 0.95, vz *= 0.95, vy += (vy < 0.06 ? 5e-4 : 0)}
 * </ul>
 * Then air friction is applied: {@code vx *= 0.98, vy *= 0.98, vz *= 0.98}.
 */
class FluidMovementTest {

    private static final double EPS = 1.0e-12;

    /** Floor at y=0 so entities falling in fluid don't hit ground immediately. */
    private static BlockSource deepWaterWorld() {
        return new BlockSource() {
            @Override public int   surfaceHeight(int x, int z)        { return -100; }
            @Override public float frictionBelow(int x, int y, int z) { return 0.6f; }
        };
    }

    /**
     * Underwater formula: vx *= 0.99 * 0.98, vy = (vy + 5e-4) * 0.98, vz *= 0.99 * 0.98.
     *
     * <p>Fail-first: without the fluid branch, LiveMovementSystem applies gravity
     * ({@code vy -= 0.04}) and air friction, yielding vy_final = (vy - 0.04) * 0.98 ≠
     * (vy + 5e-4) * 0.98 for the same initial velocity.
     */
    @Test
    void fluid_waterFormula_velocityMatches() {
        double vx0 = 1.0, vy0 = 0.0, vz0 = 0.5;
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new ItemPhysics(), new Position(0, 5, 0), new Velocity(vx0, vy0, vz0),
                        new FluidStatus(FluidStatus.WATER));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(deepWaterWorld());
            scheduler.register("live-movement", new LiveMovementSystem(),
                LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            scheduler.tick();
        }

        Velocity v = store.get(1L, Velocity.class);
        float horizFric = 0.98F;  // FRICTION_AIR is a float literal — vx/vz widen from float
        double expectedVx = vx0 * 0.99 * horizFric;
        double expectedVy = (vy0 + 5.0e-4) * 0.98;  // FRICTION_Y is double
        double expectedVz = vz0 * 0.99 * horizFric;

        assertEquals(expectedVx, v.dx(), EPS, "water: vx must use 0.99 * 0.98 multiplier");
        assertEquals(expectedVy, v.dy(), EPS, "water: vy must use buoyancy + 0.98 friction");
        assertEquals(expectedVz, v.dz(), EPS, "water: vz must use 0.99 * 0.98 multiplier");
    }

    /**
     * Under-lava formula: vx *= 0.95 * 0.98, vy = (vy + 5e-4) * 0.98, vz *= 0.95 * 0.98.
     */
    @Test
    void fluid_lavaFormula_velocityMatches() {
        double vx0 = 0.5, vy0 = -0.1, vz0 = 0.3;
        ComponentStore store = new ComponentStore();
        store.spawn(2L, new ItemPhysics(), new Position(0, 5, 0), new Velocity(vx0, vy0, vz0),
                        new FluidStatus(FluidStatus.LAVA));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(deepWaterWorld());
            scheduler.register("live-movement", new LiveMovementSystem(),
                LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            scheduler.tick();
        }

        Velocity v = store.get(2L, Velocity.class);
        float horizFric = 0.98F;
        double expectedVx = vx0 * 0.95 * horizFric;
        double expectedVy = (vy0 + 5.0e-4) * 0.98;
        double expectedVz = vz0 * 0.95 * horizFric;

        assertEquals(expectedVx, v.dx(), EPS, "lava: vx must use 0.95 * 0.98 multiplier");
        assertEquals(expectedVy, v.dy(), EPS, "lava: vy must use buoyancy + 0.98 friction");
        assertEquals(expectedVz, v.dz(), EPS, "lava: vz must use 0.95 * 0.98 multiplier");
    }

    /**
     * Buoyancy threshold: vy >= 0.06 suppresses the 5e-4 boost.
     * Fail-first: without the threshold check, vy would always get the boost.
     */
    @Test
    void fluid_noBoostAboveThreshold() {
        double vy0 = 0.1; // >= 0.06 threshold
        ComponentStore store = new ComponentStore();
        store.spawn(3L, new ItemPhysics(), new Position(0, 5, 0), new Velocity(0.0, vy0, 0.0),
                        new FluidStatus(FluidStatus.WATER));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(deepWaterWorld());
            scheduler.register("live-movement", new LiveMovementSystem(),
                LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            scheduler.tick();
        }

        // vy0 >= 0.06 → no buoyancy boost
        double expectedVy = vy0 * 0.98;
        assertEquals(expectedVy, store.get(3L, Velocity.class).dy(), EPS,
            "vy >= 0.06: no buoyancy boost must be applied");
    }

    /**
     * Dry-land entity (FluidStatus.NONE) still gets gravity — confirms the NONE branch
     * is unaffected by the fluid extension.
     */
    @Test
    void fluid_noneStatus_gravityStillApplied() {
        double vy0 = 0.0;
        ComponentStore store = new ComponentStore();
        store.spawn(4L, new ItemPhysics(), new Position(0, 5, 0), new Velocity(0.0, vy0, 0.0),
                        new FluidStatus(FluidStatus.NONE));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(deepWaterWorld());
            scheduler.register("live-movement", new LiveMovementSystem(),
                LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            scheduler.tick();
        }

        // Gravity: vy = (vy0 - 0.04) * 0.98
        double expectedVy = (vy0 - 0.04) * 0.98;
        assertEquals(expectedVy, store.get(4L, Velocity.class).dy(), EPS,
            "NONE status: gravity must still apply");
    }

    /**
     * Absent FluidStatus (no component) falls back to gravity — backward-compatible with
     * existing tests that don't set FluidStatus.
     */
    @Test
    void fluid_absentStatus_gravityApplied() {
        double vy0 = 0.0;
        ComponentStore store = new ComponentStore();
        store.spawn(5L, new ItemPhysics(), new Position(0, 5, 0), new Velocity(0.0, vy0, 0.0));
        // no FluidStatus component

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(deepWaterWorld());
            scheduler.register("live-movement", new LiveMovementSystem(),
                LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            scheduler.tick();
        }

        double expectedVy = (vy0 - 0.04) * 0.98;
        assertEquals(expectedVy, store.get(5L, Velocity.class).dy(), EPS,
            "absent FluidStatus: gravity must apply (backward-compatible)");
    }

    /** Determinism oracle: fluid movement is hash-flat across 1, 2, and 4 scheduler cores. */
    @Test
    void fluid_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() {
                ComponentStore store = new ComponentStore();
                for (long id = 1; id <= 6; id++) {
                    int kind = (id % 3 == 0) ? FluidStatus.WATER
                              : (id % 3 == 1) ? FluidStatus.LAVA : FluidStatus.NONE;
                    store.spawn(id, new ItemPhysics(),
                        new Position(id * 0.5, 50, id * 0.3),
                        new Velocity(0.1, 0.0, 0.1),
                        new FluidStatus(kind));
                }
                return store;
            }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.setBlockSource(new BlockSource() {
                    @Override public int   surfaceHeight(int x, int z)        { return -100; }
                    @Override public float frictionBelow(int x, int y, int z) { return 0.6f; }
                });
                scheduler.register("live-movement", new LiveMovementSystem(),
                    LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            }

            @Override public int ticks() { return 10; }

            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(Position.class, Velocity.class, FluidStatus.class);
            }
        };

        DeterminismHarness.replay(scenario)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }
}
