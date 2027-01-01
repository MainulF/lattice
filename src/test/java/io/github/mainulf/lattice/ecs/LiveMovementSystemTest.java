package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link LiveMovementSystem} — the live-server item-entity physics system
 * that handles gravity, floor collision, friction, and on-ground bounce.
 *
 * <p>Block data is supplied via {@link BlockSource} wired through
 * {@link PhaseScheduler#setBlockSource} — no {@code FloorY}/{@code BlockFriction}
 * ECS components; systems read block data from {@link View#blocks()} directly (§2.1).
 */
class LiveMovementSystemTest {

    private static final float GRASS_FRICTION = 0.6f;   // MC default for grass/stone/dirt
    private static final float ICE_FRICTION   = 0.98f;  // MC Block.ICE friction

    /** Flat-world block source: uniform surfaceY and uniform friction everywhere. */
    private static BlockSource flatWorld(int surfaceY, float friction) {
        return new BlockSource() {
            @Override public int   surfaceHeight(int x, int z)        { return surfaceY; }
            @Override public float frictionBelow(int x, int y, int z) { return friction; }
        };
    }

    private static DeterminismHarness.Scenario liveMovementScenario(
            int entities, int ticks, double startY, int floorY, float blockFriction) {
        return new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() {
                ComponentStore store = new ComponentStore();
                for (long id = 1; id <= entities; id++) {
                    store.spawn(id, new ItemPhysics(),
                        new Position(id * 1.0, startY, id * 0.5),
                        new Velocity(0.0, 0.0, 0.0),
                        new FluidStatus(FluidStatus.NONE));
                }
                return store;
            }
            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.setBlockSource(flatWorld(floorY, blockFriction));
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
    void sweptPathRejectsRoofWallAndUnboundedMotion() {
        BlockSource terrain = new BlockSource() {
            public int surfaceHeight(int x, int z) { return x == -1 ? 3 : 0; }
            public float frictionBelow(int x, int y, int z) { return GRASS_FRICTION; }
        };
        assertFalse(ItemPhysics.flatPath(terrain, 0, -0.9, 0, -0.2, 0.25));
        assertFalse(ItemPhysics.flatPath(terrain, 0, -1.5, 0, 0.1, 0.25));
        assertTrue(ItemPhysics.flatPath(terrain, 0, 0, -1, 0.25, 0.25));
        assertFalse(ItemPhysics.flatPath(terrain, 0, 0, 0, Double.POSITIVE_INFINITY, 1));
    }

    @Test
    void vanillaMotionIsNotIntegratedTwice() {
        ComponentStore store = new ComponentStore();
        Position pos = new Position(0, 1, 0);
        Velocity vel = new Velocity(0.6, 0, 0);
        store.spawn(1L, new ItemPhysics(true), pos, vel);
        store.spawn(2L, new ItemPhysics(), pos, vel);
        PhaseScheduler scheduler = new PhaseScheduler(store);
        scheduler.setBlockSource(flatWorld(0, GRASS_FRICTION));
        scheduler.register("live-movement", new LiveMovementSystem(),
            LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
        scheduler.tick();
        assertEquals(pos, store.get(1L, Position.class));
        assertEquals(vel, store.get(1L, Velocity.class));
        assertEquals(0.6, store.get(2L, Position.class).x());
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
        DeterminismHarness.replay(liveMovementScenario(10, 50, 100.0, 0, GRASS_FRICTION))
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    /**
     * On-ground landing: item starting at pos.y=0.03 with zero velocity hits the floor
     * (surfaceY=0) on tick 1.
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
        store.spawn(1L, new ItemPhysics(),
            new Position(0.0, 0.03, 0.0),
            new Velocity(0.0, 0.0, 0.0),
            new FluidStatus(FluidStatus.NONE));

        PhaseScheduler scheduler = new PhaseScheduler(store);
        scheduler.setBlockSource(flatWorld(0, GRASS_FRICTION));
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
        DeterminismHarness.replay(liveMovementScenario(10, 30, 0.5, 0, GRASS_FRICTION))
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
        int entities = 10;
        int ticks = 50;
        double startY = 100.0;

        ComponentStore storeA = new ComponentStore();  // LiveMovementSystem store
        ComponentStore storeB = new ComponentStore();  // MovementSystem store
        for (long id = 1; id <= entities; id++) {
            storeA.spawn(id, new ItemPhysics(),
                new Position(id * 1.0, startY, id * 0.5),
                new Velocity(0.0, 0.0, 0.0),
                new FluidStatus(FluidStatus.NONE));
            storeB.spawn(id, new ItemPhysics(),
                new Position(id * 1.0, startY, id * 0.5),
                new Velocity(0.0, 0.0, 0.0));
        }

        PhaseScheduler schedA = new PhaseScheduler(storeA);
        // floor far below — never contacted
        schedA.setBlockSource(new BlockSource() {
            @Override public int   surfaceHeight(int x, int z)        { return Integer.MIN_VALUE; }
            @Override public float frictionBelow(int x, int y, int z) { return GRASS_FRICTION; }
        });
        schedA.register("live-movement", new LiveMovementSystem(),
            LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);

        PhaseScheduler schedB = new PhaseScheduler(storeB);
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

    /**
     * Discriminating friction test (§2.1 BlockSource gate).
     *
     * <p>Two entities on ground with horizontal velocity 1.0, but on different block types:
     * entity 1 on ice (friction=0.98), entity 2 on grass (friction=0.6). After 1 tick on
     * ground their horizontal velocities must differ. This test fails if {@link BlockSource}
     * is not wired — a fallback that returns uniform friction would make both identical.
     *
     * <p>Expected after tick 1 (both on ground, starting vx=1.0):
     * <ul>
     *   <li>entity 1 (ice):   vx = 1.0 * 0.98 * 0.98 = 0.9604</li>
     *   <li>entity 2 (grass): vx = 1.0 * 0.6  * 0.98 = 0.588</li>
     * </ul>
     */
    @Test
    void liveMovementSystem_iceVsGrass_differentFrictionProducesDistinctVelocity() {
        // Entity 1 at x=0 (ice), entity 2 at x=100 (grass); both on ground at y=0.03
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new ItemPhysics(), new Position(0.0,   0.03, 0.0), new Velocity(1.0, 0.0, 0.0), new FluidStatus(FluidStatus.NONE));
        store.spawn(2L, new ItemPhysics(), new Position(100.0, 0.03, 0.0), new Velocity(1.0, 0.0, 0.0), new FluidStatus(FluidStatus.NONE));

        PhaseScheduler scheduler = new PhaseScheduler(store);
        scheduler.setBlockSource(new BlockSource() {
            @Override public int surfaceHeight(int x, int z) { return 0; }
            @Override public float frictionBelow(int blockX, int blockY, int blockZ) {
                // x < 50 → ice zone, x >= 50 → grass zone
                return blockX < 50 ? ICE_FRICTION : GRASS_FRICTION;
            }
        });
        scheduler.register("live-movement", new LiveMovementSystem(),
            LiveMovementSystem.ACCESS, Phase.MOVEMENT, 50);
        scheduler.tick();

        Velocity velIce   = store.get(1L, Velocity.class);
        Velocity velGrass = store.get(2L, Velocity.class);

        // Match system arithmetic exactly: float * float = float (then widened to double).
        double expectedIce   = 1.0 * (ICE_FRICTION   * 0.98f);
        double expectedGrass = 1.0 * (GRASS_FRICTION  * 0.98f);

        assertEquals(expectedIce,   velIce.dx(),   1e-9, "ice entity vx must match ice friction");
        assertEquals(expectedGrass, velGrass.dx(), 1e-9, "grass entity vx must match grass friction");
        assertNotEquals(velIce.dx(), velGrass.dx(),
            "ice and grass friction must produce distinct velocities — BlockSource not wired?");
    }
}
