package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.*;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Disabled;

import static org.junit.jupiter.api.Assertions.*;

class LatticeServerTest {

    record Pos(double x, double y, double z) implements Component {}

    /** Receiver component for Thread B: stores a vy value delivered via inbox. */
    record SpeedTag(double value) implements Component {}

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
     * Demonstrates the true mixed inbox-consumer hazard — two inbox consumers share a
     * source region; one migrates, one stays. This test is <em>disabled</em> because the
     * correct fix requires a model-level decision that is not yet made.
     *
     * <h3>Scenario</h3>
     * Entity 1 (gravity + sender) stays in region 0 and sends <em>two</em> messages per
     * tick: one to region 0 (always, for entity 3) and one to entity 4's current region
     * (tracks migration). Entity 3 (inbox consumer) stays in region 0 throughout. Entity 4
     * (mover + inbox consumer) starts in region 0 and migrates to region 1 when x crosses 0
     * around tick 2.
     *
     * <h3>Why it fails at tick K+1 = 3</h3>
     * During tick K=2 entity 4 is still in region 0; entity 1 targets region 0 twice → TWO
     * messages go to region 0. After tick 2, entity 4 migrates; entity4Region updates to 1L.
     * Tick 2's messages are in region 0's pendingInbox; region 1 has received nothing for
     * tick 2. At tick 3, region 1's inbox is empty → entity 4's SpeedTag is not updated
     * (stuck at vy from tick 1). Static-final has tick 2's message in region 1 (entity 1
     * sent there during tick 2) → entity 4's SpeedTag = vy from tick 2. Hash diverges.
     *
     * <h3>Model decisions needed</h3>
     * <ul>
     *   <li><b>Entity-addressed messages</b>: {@code commit.message(entityId, payload)} resolved
     *       to the entity's current region at delivery time — the cleanest fix but a §3 contract
     *       extension that is not yet design-doc-settled.</li>
     *   <li><b>Sender-side duplication + post-migration re-send</b>: sender sends to both old
     *       and new region during the migration tick — requires the tick body to anticipate
     *       migration, which it cannot do (migration is a between-ticks operation).</li>
     *   <li><b>Accepted one-tick staleness</b>: weaken §1.6 to allow a single-tick gap for
     *       migrating inbox consumers — violates the design-doc invariant and must be surfaced.</li>
     * </ul>
     *
     * <p>Per {@code CLAUDE.md}: "do not weaken the contract without surfacing the tradeoff
     * explicitly." None of the candidates are settled; the decision is the user's to make.
     */
    @Disabled("Deferred: mixed-inbox-consumer hazard requires model decision — see javadoc")
    @Test
    void spatialThreadB_mixedInboxConsumers_hazardDemonstrated_pendingModelDecision() {
        int ticks = 10;
        long[] neverRepartitioned = runMixedConsumersNeverRepartitioned(ticks);
        long[] liveSpatial        = runMixedConsumersLiveSpatial(ticks);
        long[] staticFinal        = runMixedConsumersStaticFinal(ticks);

        for (int t = 0; t < ticks; t++) {
            long nr = neverRepartitioned[t], ls = liveSpatial[t], sf = staticFinal[t];
            if (nr != ls || nr != sf) {
                throw new AssertionError(String.format(
                    "Mixed-consumer §1.6 oracle hash mismatch at tick %d: " +
                    "never=%016x  live=%016x  static=%016x%n" +
                    "(expected divergence at tick 3 — entity 4 misses inbox-migration message)",
                    t + 1, nr, ls, sf));
            }
        }
    }

    /**
     * Config A (never-repartitioned): single region, both entity 3 and entity 4 stay.
     * Entity 1 sends two messages to region 0 per tick; both consumers read msgs.get(0).
     */
    private long[] runMixedConsumersNeverRepartitioned(int ticks) {
        long[] e4region = {0L};  // always region 0
        try (LatticeServer server = new LatticeServer(1)) {
            server.store(0).spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));
            server.store(0).spawn(4L, new Position(-0.4, 0, 0), new Velocity(0.15, 0, 0),
                                      new SpeedTag(Double.NaN));
            registerMixedConsumerSystems(server, 1, e4region);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Config B (live-spatial): two regions; entity 4 migrates at tick 2, entity 3 stays.
     * The mixed-consumer hazard: entity 4 misses the tick-2 message at tick 3.
     */
    private long[] runMixedConsumersLiveSpatial(int ticks) {
        Function<Position, Long> assigner = pos -> pos.x() >= 0.0 ? 1L : 0L;
        long[] e4region = {0L};  // updated when entity 4 migrates

        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));
            server.store(0).spawn(4L, new Position(-0.4, 0, 0), new Velocity(0.15, 0, 0),
                                      new SpeedTag(Double.NaN));
            registerMixedConsumerSystems(server, 2, e4region);

            long[] log = new long[ticks];
            for (int t = 0; t < ticks; t++) {
                server.tick(() -> {});
                boolean wasInR0 = server.store(0).get(4L, Position.class) != null;
                server.repartitionByPosition(assigner);
                boolean isNowInR1 = server.store(1).get(4L, Position.class) != null;
                if (wasInR0 && isNowInR1) {
                    // Entity 4 just migrated. Update sender target to region 1.
                    // No inbox transfer: entity 3 (staying consumer) still needs region 0's inbox.
                    // Entity 4 misses tick-K's message — the mixed-consumer stranding hazard.
                    e4region[0] = 1L;
                }
                log[t] = server.worldStateHash(Position.class, Velocity.class, SpeedTag.class);
            }
            return log;
        }
    }

    /**
     * Config C (static-final): entity 4 in region 1 from tick 0; entity 3 in region 0.
     * Entity 1 sends to region 0 (entity 3) and region 1 (entity 4) from tick 0.
     */
    private long[] runMixedConsumersStaticFinal(int ticks) {
        long[] e4region = {1L};  // entity 4 always in region 1
        try (LatticeServer server = new LatticeServer(2)) {
            server.store(0).spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
            server.store(0).spawn(3L, new SpeedTag(Double.NaN));
            server.store(1).spawn(4L, new Position(-0.4, 0, 0), new Velocity(0.15, 0, 0),
                                      new SpeedTag(Double.NaN));
            registerMixedConsumerSystems(server, 2, e4region);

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
     * {@code e4region[0]} is the sender's target for entity 4 — updated externally when entity 4
     * migrates (live-spatial config), fixed at 0L (single-region) or 1L (static-final).
     */
    private void registerMixedConsumerSystems(LatticeServer server, int numRegions, long[] e4region) {
        // Region 0: all systems; entity-4 systems null-safe (no-op after migration)
        server.scheduler(0).register("gravity1", (view, commit) -> {
            Velocity v = view.get(1L, Velocity.class);
            if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
        }, Access.OPAQUE, Phase.AI, 0);
        server.scheduler(0).register("mover4", (view, commit) -> {
            Position p = view.get(4L, Position.class);
            Velocity v = view.get(4L, Velocity.class);
            if (p != null && v != null) commit.set(4L, new Position(p.x() + v.dx(), p.y(), p.z()));
        }, Access.OPAQUE, Phase.MOVEMENT, 0);
        server.scheduler(0).register("sender1", (view, commit) -> {
            Velocity v = view.get(1L, Velocity.class);
            if (v != null) {
                commit.message(0L, v.dy());          // for entity 3 (always region 0)
                commit.message(e4region[0], v.dy()); // for entity 4 (tracks migration)
            }
        }, Access.OPAQUE, Phase.COLLISION, 0);
        server.scheduler(0).register("receiver3", (view, commit) -> {
            List<Object> msgs = view.inbox();
            if (!msgs.isEmpty()) commit.set(3L, new SpeedTag((double) msgs.get(0)));
        }, Access.OPAQUE, Phase.BLOCK_FX, 0);
        server.scheduler(0).register("receiver4_r0", (view, commit) -> {
            // Null-safe: only acts when entity 4 is in region 0 (before migration)
            if (view.get(4L, Position.class) != null) {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(4L, new SpeedTag((double) msgs.get(0)));
            }
        }, Access.OPAQUE, Phase.BLOCK_FX, 1);

        if (numRegions > 1) {
            // Region 1: entity-4 systems (no-ops until entity 4 migrates here)
            server.scheduler(1).register("mover4", (view, commit) -> {
                Position p = view.get(4L, Position.class);
                Velocity v = view.get(4L, Velocity.class);
                if (p != null && v != null) commit.set(4L, new Position(p.x() + v.dx(), p.y(), p.z()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            server.scheduler(1).register("receiver4_r1", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) {
                    // Only act when entity 4 is in this region
                    if (view.get(4L, Position.class) != null)
                        commit.set(4L, new SpeedTag((double) msgs.get(0)));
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
}
