package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link LiveMovementSystem} — the live-server item-entity physics system
 * that handles gravity, floor collision, friction, and on-ground bounce.
 *
 * <p>Requires all four components to be present on each entity:
 * {@link Position}, {@link Velocity}, {@link FloorY}, {@link BlockFriction}.
 */
class LiveMovementSystemTest {

    private static final float GRASS_FRICTION = 0.6f;  // MC default for grass/stone/dirt

    private static DeterminismHarness.Scenario liveMovementScenario(
            int entities, int ticks, double startY, double floorY, float blockFriction) {
        return new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() {
                ComponentStore store = new ComponentStore();
                for (long id = 1; id <= entities; id++) {
                    store.spawn(id,
                        new Position(id * 1.0, startY, id * 0.5),
                        new Velocity(0.0, 0.0, 0.0),
                        new FloorY(floorY),
                        new BlockFriction(blockFriction));
                }
                return store;
            }
            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("live-movement", new LiveMovementSystem(),
                    LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            }
            @Override
            public int ticks() { return ticks; }
            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(Position.class, Velocity.class);
            }
        };
    }

    @Test
    void liveMovementSystem_accessIsNonOpaque() {
        assertFalse(LiveMovementSystem.ACCESS.isOpaque(),
            "LiveMovementSystem must declare its access (non-opaque) for parallel scheduling");
    }

    /** ACCESS is findable by reflection — the scheduler's registration path. */
    @Test
    void liveMovementSystem_accessFieldFoundByReflection() throws Exception {
        java.lang.reflect.Field f = LiveMovementSystem.class.getField("ACCESS");
        Access access = (Access) f.get(null);
        assertFalse(access.isOpaque(), "Reflection-path ACCESS must be non-opaque");
    }

    /**
     * Air-fall only (spawnY well above floor): flat hash at 1, 2, and 4 scheduler cores.
     * This is the Phase-1 air-fall scenario validated with the live system.
     */
    @Test
    void liveMovementSystem_airFall_flatHashAcrossCoreCounts() {
        // spawnY = 100, floor = 0: items never reach the floor in 50 ticks
        DeterminismHarness.replay(liveMovementScenario(10, 50, 100.0, 0.0, GRASS_FRICTION))
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    /**
     * On-ground landing: item starting at pos.y=0.03 with zero velocity hits the floor
     * (floorY=0.0) on tick 1.
     *
     * <p>Expected sequence on tick 1:
     * <ol>
     *   <li>gravity: vy = 0.0 - 0.04 = -0.04</li>
     *   <li>move: ny = 0.03 + (-0.04) = -0.01 &lt; 0 → clipped to 0.0, onGround = true</li>
     *   <li>friction: vy = 0.0 (Block.updateEntityMovementAfterFallOn zeroes vy for normal blocks);
     *       hFric = 0.6 * 0.98 = 0.588 (applied to vx/vz)</li>
     * </ol>
     */
    @Test
    void liveMovementSystem_onGroundLanding_correctPosition_and_velocity() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L,
            new Position(0.0, 0.03, 0.0),
            new Velocity(0.0, 0.0, 0.0),
            new FloorY(0.0),
            new BlockFriction(GRASS_FRICTION));

        PhaseScheduler scheduler = new PhaseScheduler(store);
        scheduler.register("live-movement", new LiveMovementSystem(),
            LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
        scheduler.tick();

        Position pos = store.get(1L, Position.class);
        Velocity vel = store.get(1L, Velocity.class);

        assertEquals(0.0, pos.y(), 1e-12, "pos.y must be clipped to floorY");
        assertEquals(0.0, vel.dy(), 1e-12, "vel.y must be zeroed on landing (normal block)");
        assertEquals(0.0, vel.dx(), 1e-12);
        assertEquals(0.0, vel.dz(), 1e-12);
    }

    /**
     * On-ground landing: flat world-state hash at 1, 2, and 4 cores across 30 ticks.
     * Items start near the floor (spawnY=0.5), land and settle (vy=0 on normal blocks).
     */
    @Test
    void liveMovementSystem_onGroundLanding_flatHashAcrossCoreCounts() {
        DeterminismHarness.replay(liveMovementScenario(10, 30, 0.5, 0.0, GRASS_FRICTION))
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    /**
     * Air-fall path matches the behaviour of the original {@link MovementSystem}:
     * LiveMovementSystem with a floor well below (never contacted) must produce the
     * same per-tick hash as MovementSystem, proving both systems are equivalent
     * for the air-fall case (no regression from the carve change).
     */
    @Test
    void liveMovementSystem_airFall_hashIdenticalToMovementSystem() {
        // Build two separate stores with same initial state
        int entities = 10;
        int ticks = 50;
        double startY = 100.0;

        ComponentStore storeA = new ComponentStore();  // LiveMovementSystem store
        ComponentStore storeB = new ComponentStore();  // MovementSystem store (no FloorY/BlockFriction)
        for (long id = 1; id <= entities; id++) {
            storeA.spawn(id,
                new Position(id * 1.0, startY, id * 0.5),
                new Velocity(0.0, 0.0, 0.0),
                new FloorY(-1e9),          // floor far below — never contacted
                new BlockFriction(GRASS_FRICTION));
            storeB.spawn(id,
                new Position(id * 1.0, startY, id * 0.5),
                new Velocity(0.0, 0.0, 0.0));
        }

        PhaseScheduler schedA = new PhaseScheduler(storeA);
        PhaseScheduler schedB = new PhaseScheduler(storeB);
        schedA.register("live-movement", new LiveMovementSystem(),
            LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
        schedB.register("movement", new MovementSystem(),
            MovementSystem.ACCESS, Phase.MOVEMENT, 50);

        for (int t = 0; t < ticks; t++) {
            schedA.tick();
            schedB.tick();
            long hashA = WorldStateHasher.hash(storeA, Position.class, Velocity.class);
            long hashB = WorldStateHasher.hash(storeB, Position.class, Velocity.class);
            assertEquals(hashA, hashB,
                "LiveMovementSystem and MovementSystem must produce identical hashes for air-fall (tick " + (t + 1) + ")");
        }
    }
}
