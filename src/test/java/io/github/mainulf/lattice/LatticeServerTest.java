package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class LatticeServerTest {

    record Pos(double x, double y, double z) implements Component {}

    /** Receiver component for Thread B: stores a vy value delivered via inbox. */
    record SpeedTag(double value) implements Component {}

    /**
     * Tagged payload for entity-addressed messages in the mixed-consumer scenario.
     * Receivers filter by {@code targetId} to distinguish messages in a shared region inbox.
     * Mirrors the {@code KtLightingSystem} {@code LightPayload} pattern.
     */
    record EntityMsg(long targetId, double vy) {}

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

    // ── GlobalTickThread: vanilla tick on calling thread, before ECS ─────────

    /**
     * With coordCores > 1 the coordinator submits every region (including region 0)
     * to a FixedThreadPool. Under the OLD model the vanilla-tick OPAQUE system runs
     * inside region 0's scheduler — on the pool thread, not the caller. This test
     * asserts the caller-thread guarantee that GlobalTickThread must provide.
     *
     * <p>FAIL-FIRST: this test must fail with the OPAQUE-system model (pool thread ≠
     * caller thread), then pass after {@code vanillaTick.run()} is moved to the
     * caller's scope in {@link LatticeServer#tick(Runnable)}.
     */
    @Test
    void globalTick_runsOnCallerThread_underCoordParallelism() {
        AtomicReference<Thread> capturedThread = new AtomicReference<>();
        try (LatticeServer server = new LatticeServer(1)) {
            server.setCoordinatorParallelism(2);
            server.tick(() -> capturedThread.set(Thread.currentThread()));
            assertSame(Thread.currentThread(), capturedThread.get(),
                "vanilla tick must run on the calling thread, not a coordinator pool thread");
        }
    }

    /**
     * With the OLD model the vanilla-tick OPAQUE system runs at Phase.MOVEMENT —
     * AFTER any system registered at an earlier phase (e.g. Phase.AI). The
     * GlobalTickThread contract requires vanilla to run BEFORE all ECS systems.
     *
     * <p>FAIL-FIRST: this test must fail with the OPAQUE-system model
     * (order = ["ecs", "vanilla"]), then pass after the fix (order = ["vanilla", "ecs"]).
     */
    @Test
    void globalTick_runsBeforeAllEcsSystems() {
        List<String> order = new ArrayList<>();
        try (LatticeServer server = new LatticeServer(1)) {
            server.scheduler().register("first-phase-system",
                (view, commit) -> order.add("ecs"),
                Access.OPAQUE, Phase.AI, 0);

            server.tick(() -> order.add("vanilla"));

            assertEquals(List.of("vanilla", "ecs"), order,
                "vanilla tick must execute before all ECS systems");
        }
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

    // ── Thread B: Ecosystem Cut — spatial live path ────────────────────────────

    /**
     * Gate 1: {@link LatticeServer#repartitionByPosition} is wired to the coordinator and
     * actually migrates entities. Structural test — confirms the server-level API delegates
     * correctly before any oracle test relies on it.
     */
    @Test
    void spatialThreadB_repartitionMethod_migratesEntities() {
        try (LatticeServer server = new LatticeServer(2)) {
            // Both entities start in region 0. Entity 1 (x=+5) belongs in region 1.
            server.store(0).spawn(1L, new Position(+5, 0, 0));
            server.store(0).spawn(2L, new Position(-5, 0, 0));  // stays in region 0

            server.repartitionByPosition(pos -> pos.x() >= 0.0 ? 1L : 0L);

            assertNull(server.store(0).get(1L, Position.class),
                "entity 1 must have migrated out of region 0");
            assertNotNull(server.store(1).get(1L, Position.class),
                "entity 1 must be in region 1 after repartition");
            assertNotNull(server.store(0).get(2L, Position.class),
                "entity 2 must remain in region 0");
            assertNull(server.store(1).get(2L, Position.class),
                "entity 2 must not appear in region 1");

            assertDoesNotThrow(() -> server.tick(() -> {}),
                "server must tick cleanly after repartition");
        }
    }

    /**
     * Gate 1b: {@link LatticeServer#regionIndexFor} reflects the post-repartition region.
     * Before the fix, regionFor uses entityId%N and returns 0 for entity 2 even after it
     * has migrated to region 1. After the fix, the routing map returns 1.
     */
    @Test
    void regionFor_updatesAfterRepartition() {
        try (LatticeServer server = new LatticeServer(2)) {
            // Entity 2 (id=2): 2%2=0 → starts in region 0, at x=+0.5 → belongs in region 1.
            server.store(0).spawn(2L, new Position(+0.5, 0, 0));

            server.repartitionByPosition(pos -> pos.x() >= 0.0 ? 1L : 0L);

            assertEquals(1, server.regionIndexFor(2L),
                "regionIndexFor(2) must return 1 after spatial repartition");
        }
    }

    /**
     * Gate 1c: {@link LatticeServer#syncEntity} writes to the post-repartition region,
     * not the stale entityId%N region. Before the fix, syncEntity writes a stale copy
     * into store[0] (the old region). After the fix, it writes to store[1].
     */
    @Test
    void syncEntity_routesToCorrectStoreAfterRepartition() {
        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(2L, new Position(+0.5, 0, 0));

            server.repartitionByPosition(pos -> pos.x() >= 0.0 ? 1L : 0L);
            // Entity 2 is now in store[1]; store[0] has no record of it.

            server.syncEntity(2L, +0.6, 0.0, 0.0, 0.15, 0.0, 0.0);

            assertNull(server.store(0).get(2L, Position.class),
                "syncEntity must not write a stale copy into the old region");
            assertNotNull(server.store(1).get(2L, Position.class),
                "syncEntity must write into the entity's current region");
            assertEquals(+0.6, server.store(1).get(2L, Position.class).x(), 1e-9,
                "synced position must reflect the new x value");
        }
    }

    // ── §2 sub-track C: entity lifecycle reconciliation ──────────────────────

    /**
     * Core mechanism test: an id no longer present in {@code liveIds} must be killed from its
     * owning region's store — components and all — so it stops being returned by
     * {@code query()} (and thus stops being visible to full-store scanners like MergeSystem).
     */
    @Test
    void reconcileEntityLifecycle_killsEntityNoLongerInLiveIds() {
        try (LatticeServer server = new LatticeServer(1)) {
            server.store().spawn(1L, new Position(0, 0, 0));
            server.store().spawn(2L, new Position(1, 0, 0));

            server.reconcileEntityLifecycle(Set.of(1L));

            assertNull(server.store().get(2L, Position.class),
                "an id missing from liveIds must be killed from the store");
            assertNotNull(server.store().get(1L, Position.class),
                "an id present in liveIds must be left untouched");
        }
    }

    @Test
    void reconcileEntityLifecycle_leavesStoreUntouched_whenAllIdsStillLive() {
        try (LatticeServer server = new LatticeServer(1)) {
            server.store().spawn(1L, new Position(0, 0, 0));
            server.store().spawn(2L, new Position(1, 0, 0));

            server.reconcileEntityLifecycle(Set.of(1L, 2L));

            assertNotNull(server.store().get(1L, Position.class));
            assertNotNull(server.store().get(2L, Position.class));
        }
    }

    /**
     * Multi-region isolation: reconciliation must sweep every region's store, not just
     * region 0 — mirrors the cross-region propagation gap found in §2.1 step 3 (session 57).
     */
    @Test
    void reconcileEntityLifecycle_sweepsEveryRegion() {
        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(0, 0, 0));
            server.store(1).spawn(2L, new Position(1, 0, 0));

            server.reconcileEntityLifecycle(Set.of());

            assertNull(server.store(0).get(1L, Position.class),
                "region 0's stale entry must be killed too");
            assertNull(server.store(1).get(2L, Position.class),
                "region 1's stale entry must be killed");
        }
    }

    // ── §2.3 entity SoA authority flip ───────────────────────────────────────

    /**
     * Oracle test for the §2.3 authority flip: once Position/Velocity are seeded into ECS,
     * subsequent calls to {@code seedPositionOnce}/{@code seedVelocityOnce} must be no-ops —
     * stale MC values must not overwrite engine-owned components.
     *
     * <p>This tests the guarded path used by {@link LatticeServer#syncFromMC} when
     * {@code MOVEMENT_CARVED} is set. The mechanism is the same seed-once pattern used by
     * {@code seedAgeOnce}, {@code seedPickupDelayOnce}, etc.
     *
     * <p>Fail-first (HEAD): before the mechanism, Position/Velocity have no seed-once guard
     * (syncFromMC calls {@code syncEntity} which always overwrites via {@code spawn}).
     * This oracle test does not call {@code syncEntity}; it directly calls
     * {@code seedPositionOnce}/{@code seedVelocityOnce} which are the new guarded methods.
     * On HEAD these methods do not exist, so the test fails to compile.
     * After the mechanism, they exist and return without writing when the component is present.
     *
     * <p>MC-free: uses package-private {@code seedPositionOnce}/{@code seedVelocityOnce} and
     * direct store access. No MC bootstrap required.
     */
    @Test
    void soaAuthority_seedPositionOnce_isNoOpForExistingComponent() {
        try (LatticeServer server = new LatticeServer(1)) {
            // Seed entity 1 with initial position (simulates first syncFromMC).
            server.syncEntity(1L, 0.0, 100.0, 0.0,  0.0, -0.04, 0.0);
            assertEquals(100.0, server.store().get(1L, Position.class).y(), 1e-9,
                "initial seed must set y=100");

            // Simulate ECS having moved the entity (committed a new Position after tick 1).
            server.store().set(1L, new Position(0.0, 99.5, 0.0));
            assertEquals(99.5, server.store().get(1L, Position.class).y(), 1e-9,
                "ECS position after tick 1 must be 99.5");

            // Simulate syncFromMC on tick 2: MC provides the stale pre-tick-1 value (y=100).
            // seedPositionOnce must be a no-op — ECS already has Position for this entity.
            server.seedPositionOnce(1L, 0.0, 100.0, 0.0);

            assertEquals(99.5, server.store().get(1L, Position.class).y(), 1e-9,
                "seedPositionOnce must be a no-op when Position already exists in ECS " +
                "(§2.3 authority flip: engine owns Position after first sync)");
        }
    }

    /**
     * Mirror of {@code soaAuthority_seedPositionOnce_isNoOpForExistingComponent} for Velocity.
     * Verifies the seed-once guard is applied consistently to both components.
     */
    @Test
    void soaAuthority_seedVelocityOnce_isNoOpForExistingComponent() {
        try (LatticeServer server = new LatticeServer(1)) {
            // Seed entity 1 with initial velocity (simulates first syncFromMC).
            server.syncEntity(1L, 0.0, 100.0, 0.0,  0.0, -0.04, 0.0);
            assertEquals(-0.04, server.store().get(1L, Velocity.class).dy(), 1e-9,
                "initial seed must set dy=-0.04");

            // Simulate ECS updating velocity after tick 1 (gravity applied again).
            server.store().set(1L, new Velocity(0.0, -0.08, 0.0));
            assertEquals(-0.08, server.store().get(1L, Velocity.class).dy(), 1e-9,
                "ECS velocity after tick 1 must be dy=-0.08");

            // Simulate syncFromMC on tick 2: MC provides the stale pre-tick-1 value.
            server.seedVelocityOnce(1L, 0.0, -0.04, 0.0);

            assertEquals(-0.08, server.store().get(1L, Velocity.class).dy(), 1e-9,
                "seedVelocityOnce must be a no-op when Velocity already exists in ECS " +
                "(§2.3 authority flip: engine owns Velocity after first sync)");
        }
    }

    /**
     * Positive case: {@code seedPositionOnce} and {@code seedVelocityOnce} DO set the
     * component when the entity has never been seen before (first syncFromMC for a new entity).
     */
    @Test
    void soaAuthority_seedOnce_seedsFreshEntity() {
        try (LatticeServer server = new LatticeServer(1)) {
            // Entity 5 has never been seeded — store has no record of it.
            assertNull(server.store().get(5L, Position.class),
                "fresh entity must not have Position before first seed");

            // First call to seedPositionOnce must register and set the component.
            server.store().spawn(5L);  // register entity (simulates syncFromMC pre-step)
            server.seedPositionOnce(5L, 3.0, 50.0, 7.0);
            server.seedVelocityOnce(5L, 0.1, -0.04, 0.2);

            assertEquals(50.0, server.store().get(5L, Position.class).y(), 1e-9,
                "seedPositionOnce must set y=50 for a fresh entity");
            assertEquals(-0.04, server.store().get(5L, Velocity.class).dy(), 1e-9,
                "seedVelocityOnce must set dy=-0.04 for a fresh entity");
        }
    }

    // ── Critical-path item 3: chunk-ownership spatial regions ──────────────────

    /**
     * {@link LatticeServer#regionForChunk} is a pure, deterministic function of chunk coords,
     * and a single region owns every chunk. The foundation of chunk-ownership sharding: the
     * same chunk always maps to the same region (so a chunk is never split across regions).
     */
    @Test
    void regionForChunk_isPureAndOwnsWholeChunks() {
        try (LatticeServer server = new LatticeServer(4)) {
            int a = server.regionForChunk(3, -7);
            assertEquals(a, server.regionForChunk(3, -7), "same chunk → same region (pure function)");
            assertTrue(a >= 0 && a < 4, "region index must be in [0, numRegions)");
        }
        try (LatticeServer one = new LatticeServer(1)) {
            assertEquals(0, one.regionForChunk(100, -100), "single region owns every chunk");
        }
    }

    /**
     * Discriminating test for chunk-ownership routing (replaces {@code entityId % numRegions}).
     * Entities placed in distinct chunks are routed, after {@link LatticeServer#repartitionBySpatialChunk},
     * to the region that <em>owns their chunk</em> — not the region implied by their id. Two
     * entities in the <em>same</em> chunk must co-locate, proving a chunk is never split.
     *
     * <p>Fail-first: without spatial repartition the entities stay in their {@code id % 4}
     * regions, so {@code regionIndexFor(id)} would not equal {@code regionForChunk(chunk)} unless
     * the id-hash happened to coincide — the same-chunk co-location assertion in particular
     * fails under id sharding (entities 1 and 99 hash to regions 1 and 3).
     */
    @Test
    void repartitionBySpatialChunk_routesByChunkOwnership() {
        try (LatticeServer server = new LatticeServer(4)) {
            long[] ids    = {1L, 2L, 3L, 4L};
            int[]  chunkX = {0, 1, 2, 3};
            for (int i = 0; i < ids.length; i++) {
                server.syncEntity(ids[i], chunkX[i] * 16 + 1, 0, 0.5, 0, 0, 0);
            }
            server.repartitionBySpatialChunk();

            for (int i = 0; i < ids.length; i++) {
                int owner = server.regionForChunk(chunkX[i], 0);
                assertEquals(owner, server.regionIndexFor(ids[i]),
                    "entity " + ids[i] + " must live in the region that owns its chunk");
                assertNotNull(server.store(owner).get(ids[i], Position.class),
                    "entity " + ids[i] + " components must have migrated into the owning store");
            }

            // Two entities in the SAME chunk (0,0) must share a region — chunks are atomic.
            server.syncEntity(99L, 1, 0, 0.5, 0, 0, 0);
            server.repartitionBySpatialChunk();
            assertEquals(server.regionIndexFor(1L), server.regionIndexFor(99L),
                "entities in the same chunk share a region (a chunk is never split)");
        }
    }

    /**
     * Crossing a chunk boundary into another region's territory migrates the entity (and its
     * components) on the next {@link LatticeServer#repartitionBySpatialChunk} — the live
     * split/merge precondition. Old region must no longer hold the entity.
     */
    @Test
    void repartitionBySpatialChunk_migratesEntityOnChunkCrossing() {
        try (LatticeServer server = new LatticeServer(4)) {
            server.syncEntity(7L, 1, 0, 0.5, 0, 0, 0);     // chunk (0,0)
            server.repartitionBySpatialChunk();
            int home = server.regionIndexFor(7L);
            assertEquals(server.regionForChunk(0, 0), home);

            // Find a chunk owned by a different region.
            int destChunkX = -1;
            for (int cx = 1; cx < 1024; cx++) {
                if (server.regionForChunk(cx, 0) != home) { destChunkX = cx; break; }
            }
            assertTrue(destChunkX > 0, "expected to find a chunk owned by another region");

            server.syncEntity(7L, destChunkX * 16 + 1, 0, 0.5, 0, 0, 0);
            server.repartitionBySpatialChunk();

            int moved = server.regionIndexFor(7L);
            assertEquals(server.regionForChunk(destChunkX, 0), moved,
                "entity must migrate to the region owning its new chunk");
            assertNotEquals(home, moved, "crossing into another region's chunk must repartition");
            assertNull(server.store(home).get(7L, Position.class),
                "old region must no longer hold the migrated entity");
        }
    }

    /**
     * Auto-drive loop: simulates the server-tick sequence
     * syncEntity → repartitionBySpatialChunk → syncEntity (next tick) → repartitionBySpatialChunk.
     *
     * <p>Verifies that the routing map is stable after the first repartition, and that after
     * a simulated chunk crossing the entity migrates to the correct owning region on the next
     * auto-drive call. Position data must survive the migration intact.
     */
    @Test
    void spatialAutoDriver_loopMaintainsChunkOwnership() {
        try (LatticeServer server = new LatticeServer(4)) {
            // Tick 1: entity at x=1 → chunk (0,0)
            server.syncEntity(5L, 1.0, 0, 0.5, 0, 0, 0);
            server.repartitionBySpatialChunk();
            int r0 = server.regionIndexFor(5L);
            assertEquals(server.regionForChunk(0, 0), r0,
                "after first auto-drive, entity must be in the region owning chunk (0,0)");

            // Find a chunk owned by a different region
            int destChunkX = -1;
            for (int cx = 1; cx < 1024; cx++) {
                if (server.regionForChunk(cx, 0) != r0) { destChunkX = cx; break; }
            }
            assertTrue(destChunkX > 0, "expected a chunk owned by a different region");

            // Tick 2: entity moved to new chunk. syncEntity writes to r0 (routing map not yet
            // updated); auto-drive then migrates the entity to the owning region for destChunkX.
            double newX = destChunkX * 16 + 2.0;
            server.syncEntity(5L, newX, 0, 0.5, 0, 0, 0);
            // Routing map still points to r0 before the next repartition
            assertEquals(r0, server.regionIndexFor(5L),
                "routing map unchanged until next repartitionBySpatialChunk");

            server.repartitionBySpatialChunk();
            int r1 = server.regionIndexFor(5L);
            assertEquals(server.regionForChunk(destChunkX, 0), r1,
                "after second auto-drive, entity must be in the region owning its new chunk");
            assertNotEquals(r0, r1, "entity must have migrated to a different region");

            // Position must have migrated with the entity
            Position pos = server.store(r1).get(5L, Position.class);
            assertNotNull(pos, "position component must survive migration");
            assertEquals(newX, pos.x(), 1e-9, "position x must match what was synced this tick");

            // Old region must no longer hold the entity
            assertNull(server.store(r0).get(5L, Position.class),
                "old region must not retain the migrated entity");
        }
    }

    /**
     * Gate 2: the mixed-migrating/non-migrating inbox consumer case (§1.6 hazard).
     *
     * <p>Entity 1 sends {@code commit.message(0L, vy)} each tick (always targets region 0).
     * Entity 2 (non-inbox mover) migrates from region 0 to region 1 when its x crosses 0
     * (around tick 4). Entity 3 (inbox consumer) stays in region 0 throughout.
     *
     * <p>No inbox transfer is performed when entity 2 migrates — entity 3 is still in
     * region 0 and needs those messages. This is the mixed case: moving entity (entity 2)
     * and staying inbox consumer (entity 3) share the source region.
     *
     * <p>Liveness: after 10 ticks entity 3's SpeedTag must equal −0.04×9 = −0.36
     * (all messages delivered; none stolen by entity 2's migration).
     */
    @Test
    void spatialThreadB_inboxConsumerUnaffectedByPeerMigration() {
        int ticks = 10;
        Function<Position, Long> assigner = pos -> pos.x() >= 0.0 ? 1L : 0L;

        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(-10, 100, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(2L, new Position(-0.5, 100, 0), new Velocity(0.15, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));

            // Region 0: all systems. Entity-2 systems null-safe → no-ops after migration.
            server.scheduler(0).register("gravity", (view, commit) -> {
                Velocity v1 = view.get(1L, Velocity.class);
                if (v1 != null) commit.set(1L, new Velocity(v1.dx(), v1.dy() - 0.04, v1.dz()));
                Velocity v2 = view.get(2L, Velocity.class);
                if (v2 != null) commit.set(2L, new Velocity(v2.dx(), v2.dy() - 0.04, v2.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(0).register("mover2", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                Velocity v = view.get(2L, Velocity.class);
                if (p != null && v != null)
                    commit.set(2L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            server.scheduler(0).register("sender1", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(0L, v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
            server.scheduler(0).register("receiver3", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(3L, new SpeedTag((double) msgs.get(0)));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            // Region 1: entity-2 systems (no-ops until entity 2 migrates here)
            server.scheduler(1).register("gravity2", (view, commit) -> {
                Velocity v = view.get(2L, Velocity.class);
                if (v != null) commit.set(2L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(1).register("mover2", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                Velocity v = view.get(2L, Velocity.class);
                if (p != null && v != null)
                    commit.set(2L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                // Spatial repartition: no inbox transfer — entity 3 (inbox consumer) stays in
                // region 0. The inbox for entity 3 is undisturbed by entity 2's migration.
                server.repartitionByPosition(assigner);
            }

            // Entity 2 must have crossed x=0 and migrated to region 1.
            assertNull(server.store(0).get(2L, Position.class),
                "entity 2 must have migrated to region 1");
            assertNotNull(server.store(1).get(2L, Position.class),
                "entity 2 must be in region 1 after crossing x=0");

            // Entity 3 must have received all of entity 1's messages — none lost.
            // After 10 ticks: SpeedTag = entity 1's vy from tick 8 = −0.04×9 = −0.36.
            double expectedSpeedTag = -0.04 * (ticks - 1);
            SpeedTag tag = server.store(0).get(3L, SpeedTag.class);
            assertNotNull(tag, "entity 3's SpeedTag must be present in region 0");
            assertEquals(expectedSpeedTag, tag.value(), 1e-12,
                "entity 3 must have received all messages from entity 1 " +
                "(inbox not stolen by entity 2's migration — the mixed inbox consumer case)");
        }
    }

    /**
     * Gate 3: §1.6 oracle — spatial live path at the LatticeServer integration level.
     *
     * <p>Scenario: entity 1 (gravity + sender, stays in region 0), entity 2 (mover,
     * crosses x=0 around tick 4 and migrates to region 1), entity 3 (inbox consumer,
     * stays in region 0). This is the mixed-migrating/non-migrating inbox consumer case.
     *
     * <p>Three configs must produce bit-identical per-tick world-state hashes:
     * <ol>
     *   <li><b>Never-repartitioned:</b> single region, entity 2 stays alongside entity 3.</li>
     *   <li><b>Live-spatial:</b> two regions, entity 2 migrates; no inbox transfer
     *       (entity 3 is the inbox consumer and stays — entity 2 does not consume inbox).</li>
     *   <li><b>Static-final:</b> two regions, entity 2 in region 1 from tick 0.</li>
     * </ol>
     *
     * <p>Liveness: entity 3's SpeedTag must reach −0.04×(ticks−1) by the last tick,
     * proving inbox delivery was complete and uninterrupted in config A.
     */
    @Test
    void spatialThreadB_mixedInboxConsumer_hashFlatAcrossNeverSpatialAndStatic() {
        int ticks = 40;
        long[] neverRepartitioned = runThreadBNeverRepartitioned(ticks);
        long[] liveSpatial        = runThreadBLiveSpatial(ticks, 1);
        long[] staticFinal        = runThreadBStaticFinal(ticks);

        // Liveness: hash must change across ticks and must be non-trivial.
        assertNotEquals(0L, neverRepartitioned[ticks - 1], "hash must be non-trivial");
        assertNotEquals(neverRepartitioned[0], neverRepartitioned[ticks - 1],
            "world state must change across ticks — scenario must be non-degenerate");

        for (int t = 0; t < ticks; t++) {
            long nr = neverRepartitioned[t], ls = liveSpatial[t], sf = staticFinal[t];
            if (nr != ls || nr != sf) {
                throw new AssertionError(String.format(
                    "Thread B §1.6 oracle hash mismatch at tick %d: " +
                    "never=%016x  live=%016x  static=%016x",
                    t + 1, nr, ls, sf));
            }
        }
    }

    /**
     * Gate 4: flat hash across coordinator parallelism levels for the live-spatial config.
     * Proves that region-parallel ticking (axis A) does not break the §1.6 invariant
     * when spatial repartition is active between ticks.
     */
    @Test
    void spatialThreadB_hashFlatAcrossCoordCores() {
        int ticks = 40;
        long[] cores1 = runThreadBLiveSpatial(ticks, 1);
        long[] cores2 = runThreadBLiveSpatial(ticks, 2);
        long[] cores4 = runThreadBLiveSpatial(ticks, 4);

        for (int t = 0; t < ticks; t++) {
            long a = cores1[t], b = cores2[t], c = cores4[t];
            if (a != b || a != c) {
                throw new AssertionError(String.format(
                    "Thread B coord-cores hash mismatch at tick %d: " +
                    "A=1=%016x  A=2=%016x  A=4=%016x",
                    t + 1, a, b, c));
            }
        }
    }

    // ── Thread B helpers ──────────────────────────────────────────────────────

    /**
     * Config A (never-repartitioned): single region, entity 2 never migrates.
     * Entity 1 self-messages region 0; entity 3 reads inbox.
     */
    private long[] runThreadBNeverRepartitioned(int ticks) {
        try (LatticeServer server = new LatticeServer(1)) {
            server.store(0).spawn(1L, new Position(-10, 100, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(2L, new Position(-0.5, 100, 0), new Velocity(0.15, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));

            server.scheduler(0).register("gravity", (view, commit) -> {
                Velocity v1 = view.get(1L, Velocity.class);
                if (v1 != null) commit.set(1L, new Velocity(v1.dx(), v1.dy() - 0.04, v1.dz()));
                Velocity v2 = view.get(2L, Velocity.class);
                if (v2 != null) commit.set(2L, new Velocity(v2.dx(), v2.dy() - 0.04, v2.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(0).register("mover2", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                Velocity v = view.get(2L, Velocity.class);
                if (p != null && v != null)
                    commit.set(2L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            server.scheduler(0).register("sender1", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(0L, v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
            server.scheduler(0).register("receiver3", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(3L, new SpeedTag((double) msgs.get(0)));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Config B (live-spatial): two regions; entity 2 migrates when its x crosses 0.
     * No inbox transfer — entity 3 is the inbox consumer and stays in region 0.
     * Entity 1 always sends to region 0 (entity 3's region throughout).
     */
    private long[] runThreadBLiveSpatial(int ticks, int coordCores) {
        Function<Position, Long> assigner = pos -> pos.x() >= 0.0 ? 1L : 0L;

        try (LatticeServer server = new LatticeServer(2)) {
            server.setCoordinatorParallelism(coordCores);

            server.store(0).spawn(1L, new Position(-10, 100, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(2L, new Position(-0.5, 100, 0), new Velocity(0.15, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));

            // Region 0: all systems. Entity-2 gravity/mover are null-safe → no-ops after migration.
            server.scheduler(0).register("gravity", (view, commit) -> {
                Velocity v1 = view.get(1L, Velocity.class);
                if (v1 != null) commit.set(1L, new Velocity(v1.dx(), v1.dy() - 0.04, v1.dz()));
                Velocity v2 = view.get(2L, Velocity.class);
                if (v2 != null) commit.set(2L, new Velocity(v2.dx(), v2.dy() - 0.04, v2.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(0).register("mover2", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                Velocity v = view.get(2L, Velocity.class);
                if (p != null && v != null)
                    commit.set(2L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            server.scheduler(0).register("sender1", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                // Always targets region 0 — entity 3 stays there; entity 2 does not consume inbox.
                if (v != null) commit.message(0L, v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
            server.scheduler(0).register("receiver3", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(3L, new SpeedTag((double) msgs.get(0)));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            // Region 1: entity-2 systems only (no-ops until entity 2 migrates here)
            server.scheduler(1).register("gravity2", (view, commit) -> {
                Velocity v = view.get(2L, Velocity.class);
                if (v != null) commit.set(2L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(1).register("mover2", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                Velocity v = view.get(2L, Velocity.class);
                if (p != null && v != null)
                    commit.set(2L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                // Spatial repartition after each tick. No inbox transfer in the mixed case:
                // entity 3 (inbox consumer) stays in region 0; entity 2 (non-inbox) migrates.
                server.repartitionByPosition(assigner);
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Config C (static-final): two regions; entity 2 in region 1 from tick 0.
     * Entity 1 and entity 3 in region 0 throughout.
     */
    private long[] runThreadBStaticFinal(int ticks) {
        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(-10, 100, 0), new Velocity(0, 0, 0));
            server.store(1).spawn(2L, new Position(-0.5, 100, 0), new Velocity(0.15, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));

            // Region 0: entity 1 + entity 3 systems
            server.scheduler(0).register("gravity1", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(0).register("sender1", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(0L, v.dy());  // self-message to region 0 for entity 3
            }, Access.OPAQUE, Phase.COLLISION, 0);
            server.scheduler(0).register("receiver3", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(3L, new SpeedTag((double) msgs.get(0)));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            // Region 1: entity 2 systems
            server.scheduler(1).register("gravity2", (view, commit) -> {
                Velocity v = view.get(2L, Velocity.class);
                if (v != null) commit.set(2L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            server.scheduler(1).register("mover2", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                Velocity v = view.get(2L, Velocity.class);
                if (p != null && v != null)
                    commit.set(2L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    // ── Thread B hazard demonstration ─────────────────────────────────────────

    /**
     * §1.6 oracle for the true mixed inbox-consumer case: two inbox consumers share a source
     * region; one migrates, one stays. Resolved via {@code commit.messageToEntity} — the
     * coordinator defers resolution to the start of the next tick (after repartition), so
     * messages follow the migrating entity across region boundaries (§1.6).
     *
     * <h3>Scenario</h3>
     * Entity 1 (gravity + sender) stays in region 0. It sends entity-addressed messages to
     * entity 3 and entity 4 each tick. Entity 3 (inbox consumer) stays in region 0. Entity 4
     * (mover + inbox consumer) starts in region 0 and migrates to region 1 when x crosses 0.
     *
     * <h3>Three configs must produce bit-identical per-tick hashes</h3>
     * <ol>
     *   <li><b>Never-repartitioned:</b> single region; entity 4 never migrates.</li>
     *   <li><b>Live-spatial:</b> entity 4 migrates; entity-addressed routing follows it.</li>
     *   <li><b>Static-final:</b> entity 4 in region 1 from tick 0.</li>
     * </ol>
     */
    @Test
    void spatialThreadB_mixedInboxConsumers_entityAddressedMessages_hashFlatAcrossAllConfigs() {
        int ticks = 10;
        long[] neverRepartitioned = runMixedConsumersNeverRepartitioned(ticks);
        long[] liveSpatial        = runMixedConsumersLiveSpatial(ticks);
        long[] staticFinal        = runMixedConsumersStaticFinal(ticks);

        for (int t = 0; t < ticks; t++) {
            long nr = neverRepartitioned[t], ls = liveSpatial[t], sf = staticFinal[t];
            if (nr != ls || nr != sf) {
                throw new AssertionError(String.format(
                    "Mixed-consumer §1.6 oracle hash mismatch at tick %d: " +
                    "never=%016x  live=%016x  static=%016x",
                    t + 1, nr, ls, sf));
            }
        }
    }

    /**
     * Config A (never-repartitioned): single region, both entity 3 and entity 4 stay.
     * Entity 1 sends entity-addressed messages to entity 3 and entity 4 each tick.
     */
    private long[] runMixedConsumersNeverRepartitioned(int ticks) {
        try (LatticeServer server = new LatticeServer(1)) {
            server.store(0).spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));
            server.store(0).spawn(4L, new Position(-0.4, 0, 0), new Velocity(0.15, 0, 0),
                                      new SpeedTag(Double.NaN));
            registerMixedConsumerSystems(server, 1);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Config B (live-spatial): two regions; entity 4 migrates when x crosses 0, entity 3 stays.
     * Entity-addressed messages follow entity 4 to its new region — no manual target tracking.
     */
    private long[] runMixedConsumersLiveSpatial(int ticks) {
        Function<Position, Long> assigner = pos -> pos.x() >= 0.0 ? 1L : 0L;

        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));
            server.store(0).spawn(4L, new Position(-0.4, 0, 0), new Velocity(0.15, 0, 0),
                                      new SpeedTag(Double.NaN));
            registerMixedConsumerSystems(server, 2);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                // Repartition: entity 4 migrates to region 1 when its x crosses 0.
                // No inbox transfer needed — entity-addressed routing follows the entity.
                server.repartitionByPosition(assigner);
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Config C (static-final): entity 4 in region 1 from tick 0; entity 3 in region 0.
     * Entity-addressed messages route to each entity's region from tick 0.
     */
    private long[] runMixedConsumersStaticFinal(int ticks) {
        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));
            server.store(1).spawn(4L, new Position(-0.4, 0, 0), new Velocity(0.15, 0, 0),
                                      new SpeedTag(Double.NaN));
            registerMixedConsumerSystems(server, 2);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Register systems for the mixed-consumer scenario on a LatticeServer with 1 or 2 regions.
     *
     * <p>Entity 1 sends entity-addressed messages to entity 3 and entity 4 each tick using
     * {@code commit.messageToEntity} — the coordinator resolves the target region after any
     * between-tick repartition, so messages follow entity 4 across migrations. Receivers filter
     * by {@code EntityMsg.targetId} (the established pattern from {@code KtLightingSystem}).
     */
    private void registerMixedConsumerSystems(LatticeServer server, int numRegions) {
        // Region 0: gravity, mover4 (null-safe after migration), sender, receiver3, receiver4
        server.scheduler(0).register("gravity1", (view, commit) -> {
            Velocity v = view.get(1L, Velocity.class);
            if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
        }, Access.OPAQUE, Phase.AI, 0);
        server.scheduler(0).register("mover4", (view, commit) -> {
            Position p = view.get(4L, Position.class);
            Velocity v = view.get(4L, Velocity.class);
            if (p != null && v != null) commit.set(4L, new Position(p.x() + v.dx(), p.y(), p.z()));
        }, Access.OPAQUE, Phase.MOVEMENT, 0);
        // Sender uses entity-addressed messages — coordinator resolves target region after repartition.
        server.scheduler(0).register("sender1", (view, commit) -> {
            Velocity v = view.get(1L, Velocity.class);
            if (v != null) {
                commit.messageToEntity(3L, new EntityMsg(3L, v.dy()));
                commit.messageToEntity(4L, new EntityMsg(4L, v.dy()));
            }
        }, Access.OPAQUE, Phase.COLLISION, 0);
        // Receiver 3 filters inbox for its own EntityMsg; ignores messages for entity 4.
        server.scheduler(0).register("receiver3", (view, commit) -> {
            for (Object msg : view.inbox()) {
                if (msg instanceof EntityMsg m && m.targetId() == 3L)
                    commit.set(3L, new SpeedTag(m.vy()));
            }
        }, Access.OPAQUE, Phase.BLOCK_FX, 0);
        // Receiver 4 in region 0: active only while entity 4 is here (before migration).
        server.scheduler(0).register("receiver4_r0", (view, commit) -> {
            if (view.get(4L, Position.class) != null) {
                for (Object msg : view.inbox()) {
                    if (msg instanceof EntityMsg m && m.targetId() == 4L)
                        commit.set(4L, new SpeedTag(m.vy()));
                }
            }
        }, Access.OPAQUE, Phase.BLOCK_FX, 1);

        if (numRegions > 1) {
            // Region 1: mover4 + receiver4 (active after entity 4 migrates here).
            server.scheduler(1).register("mover4", (view, commit) -> {
                Position p = view.get(4L, Position.class);
                Velocity v = view.get(4L, Velocity.class);
                if (p != null && v != null) commit.set(4L, new Position(p.x() + v.dx(), p.y(), p.z()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            server.scheduler(1).register("receiver4_r1", (view, commit) -> {
                if (view.get(4L, Position.class) != null) {
                    for (Object msg : view.inbox()) {
                        if (msg instanceof EntityMsg m && m.targetId() == 4L)
                            commit.set(4L, new SpeedTag(m.vy()));
                    }
                }
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);
        }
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

    // ── Density-driven split/merge decision logic (cheap unit coverage; live proof is
    //    replayDiff -Dlattice.dynamicSplitMerge=true -Dlattice.regions=2 — see DECISIONS.md) ──

    @Test
    void densityMerge_doesNotFire_whileRegion1CountAboveThreshold() {
        assertFalse(LatticeServer.densityMergeShouldFire(Map.of(0L, 6L, 1L, 5L), false));
    }

    @Test
    void densityMerge_fires_whenRegion1CountAtThreshold() {
        assertTrue(LatticeServer.densityMergeShouldFire(Map.of(0L, 5L, 1L, 4L), false));
    }

    @Test
    void densityMerge_fires_whenRegion1CountBelowThreshold() {
        assertTrue(LatticeServer.densityMergeShouldFire(Map.of(0L, 5L, 1L, 0L), false));
    }

    @Test
    void densityMerge_doesNotRefire_onceAlreadyMerged() {
        assertFalse(LatticeServer.densityMergeShouldFire(Map.of(0L, 5L, 1L, 4L), true));
    }

    @Test
    void densityMerge_doesNotFire_whenRegion1Absent() {
        assertFalse(LatticeServer.densityMergeShouldFire(Map.of(0L, 5L), false));
    }

    @Test
    void densitySplit_doesNotFire_beforeMergeHasFired() {
        assertFalse(LatticeServer.densitySplitShouldFire(Map.of(0L, 9L), false, false));
    }

    @Test
    void densitySplit_doesNotFire_whileRegion0CountBelowThreshold() {
        assertFalse(LatticeServer.densitySplitShouldFire(Map.of(0L, 7L), true, false));
    }

    @Test
    void densitySplit_fires_whenMergedAndRegion0CountAtThreshold() {
        assertTrue(LatticeServer.densitySplitShouldFire(Map.of(0L, 8L), true, false));
    }

    @Test
    void densitySplit_doesNotFire_whileRegion1StillPresent() {
        // Region 1 reappearing means the merge hasn't actually consolidated (or a prior split
        // already re-registered it) — re-splitting again would be a double-fire.
        assertFalse(LatticeServer.densitySplitShouldFire(Map.of(0L, 9L, 1L, 1L), true, false));
    }

    @Test
    void densitySplit_doesNotRefire_onceAlreadySplit() {
        assertFalse(LatticeServer.densitySplitShouldFire(Map.of(0L, 9L), true, true));
    }
}
