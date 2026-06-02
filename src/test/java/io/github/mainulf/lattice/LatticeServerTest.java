package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.*;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LatticeServerTest {

    record Pos(double x, double y, double z) implements Component {}

    // ── Opaque vanilla-tick seam ──────────────────────────────────────────────

    @Test
    void tick_invokesVanillaTickRunnable() {
        LatticeServer server = new LatticeServer();
        AtomicInteger callCount = new AtomicInteger();

        server.tick(callCount::incrementAndGet);
        server.tick(callCount::incrementAndGet);
        server.tick(callCount::incrementAndGet);

        assertEquals(3, callCount.get(), "vanilla tick runnable must be called once per tick");
    }

    @Test
    void tick_persistentSchedulerComposesWithExtraSystem() {
        LatticeServer server = new LatticeServer();

        // Register a real ECS system alongside the opaque vanilla-tick wrapper.
        // If LatticeServer created a throwaway scheduler each tick, this registration
        // would be silently ignored. Here we verify it is not.
        server.store().spawn(1L, new Pos(0, 0, 0));
        Access writePos = Access.builder().writes(Pos.class).build();
        server.scheduler().register("mover", (view, commit) ->
            commit.set(1L, new Pos(99, 0, 0)), writePos, Phase.COLLISION, 0);

        server.tick(() -> {}); // vanilla tick does nothing

        assertEquals(99.0, server.store().get(1L, Pos.class).x(),
            "system registered on persistent scheduler must run each tick");
    }

    @Test
    void tick_runnableSwappedEachTick() {
        LatticeServer server = new LatticeServer();
        AtomicInteger counter = new AtomicInteger();

        server.tick(() -> counter.addAndGet(1));
        server.tick(() -> counter.addAndGet(10));
        server.tick(() -> counter.addAndGet(100));

        assertEquals(111, counter.get(), "each tick must use the current runnable");
    }

    // ── WorldStateHasher precision ────────────────────────────────────────────

    /**
     * Two positions that differ only in the 53rd bit of the double (below Float precision).
     * Java record hashCode folds to 32 bits and would see them as equal under some inputs;
     * the record-reflection hasher must distinguish them at full 64-bit precision.
     */
    @Test
    void worldStateHasher_distinguishesSubFloatDifference() {
        ComponentStore storeA = new ComponentStore();
        ComponentStore storeB = new ComponentStore();

        double base = 1.0;
        double tiny = Math.ulp(base); // one ULP difference

        storeA.spawn(1L, new Pos(base, 0, 0));
        storeB.spawn(1L, new Pos(base + tiny, 0, 0));

        long hashA = WorldStateHasher.hash(storeA, Pos.class);
        long hashB = WorldStateHasher.hash(storeB, Pos.class);

        assertNotEquals(hashA, hashB,
            "hasher must distinguish positions differing by 1 ULP");
    }

    // ── Milestone S: multi-region coordinator path ────────────────────────────

    /**
     * LatticeServer(4) distributes entities across 4 regions by entityId % 4.
     * The multi-store hash must be identical at every tick regardless of whether
     * the entities are split across 4 regions or concentrated in 1 region —
     * proving that the region partition is outcome-neutral (§1.6 in the integration layer).
     *
     * <p>Also verifies the flat-hash invariant across (A=1,B=1) and (A=1,B=4) for
     * the multi-region case specifically, composing with the RegionCoordinatorTest results.
     */
    @Test
    void multiRegion_coordinatorPath_hashMatchesSingleRegionAndFlatAcrossConfigs() {
        int ticks = 50;
        long[] singleRegion  = runLatticeServerScenario(1, 1, 1, ticks);
        long[] multiSerial   = runLatticeServerScenario(4, 1, 1, ticks);
        long[] multiAxisB    = runLatticeServerScenario(4, 1, 4, ticks);

        // All three must be bit-identical: proves multi-store hash == single-store hash,
        // and that B-axis entity splitting doesn't affect it.
        for (int t = 0; t < ticks; t++) {
            if (singleRegion[t] != multiSerial[t] || singleRegion[t] != multiAxisB[t]) {
                throw new AssertionError(String.format(
                    "Hash mismatch at tick %d: N=1=%016x  N=4,B=1=%016x  N=4,B=4=%016x",
                    t + 1, singleRegion[t], multiSerial[t], multiAxisB[t]));
            }
        }

        // Liveness: after 50 ticks of gravity + movement entities must have fallen.
        assertNotEquals(0L, singleRegion[ticks - 1], "hash must be non-trivial");
        assertNotEquals(singleRegion[0], singleRegion[ticks - 1],
            "world state must change across ticks");
    }

    /**
     * LatticeServer.close() shuts down coordinator + all region schedulers without error.
     */
    @Test
    void multiRegion_close_doesNotThrow() {
        assertDoesNotThrow(() -> {
            try (LatticeServer server = new LatticeServer(4)) {
                server.setCoordinatorParallelism(2);
                server.setSchedulerParallelism(2);
                for (int i = 0; i < 4; i++) {
                    server.store(i).spawn(i + 1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
                }
                server.tick(() -> {});
            }
        });
    }

    /**
     * Run a gravity + movement scenario using LatticeServer(numRegions).
     * Always spawns 100 entities (ids 1..100) distributed to regions by entityId%numRegions.
     * The multi-store hash must equal the single-store hash for any numRegions,
     * because the FNV is computed over globally-sorted entity IDs in both cases.
     */
    private long[] runLatticeServerScenario(int numRegions, int coordCores, int schedCores, int ticks) {
        int totalEntities = 100; // fixed regardless of numRegions

        try (LatticeServer server = new LatticeServer(numRegions)) {
            server.setCoordinatorParallelism(coordCores);
            server.setSchedulerParallelism(schedCores);

            // Spawn entities into their owning region's store.
            for (long id = 1; id <= totalEntities; id++) {
                int ri = (int)(id % numRegions);
                server.store(ri).spawn(id, new Position(id, 100.0, 0), new Velocity(0, 0, 0));
            }

            // Register gravity + movement on every region.
            for (int i = 0; i < numRegions; i++) {
                server.scheduler(i).register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);

                server.scheduler(i).register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {}); // no vanilla work in unit test
                log[t] = server.worldStateHash(Position.class, Velocity.class);
            }
            return log;
        }
    }
}
