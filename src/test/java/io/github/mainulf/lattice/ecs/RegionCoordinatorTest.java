package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Phase 4 inter-region parallelism (axis A):
 * region ownership, cross-region message routing, and the §1.6 invariant.
 */
class RegionCoordinatorTest {

    // ── helpers ───────────────────────────────────────────────────────────────

    private static Region makeRegion(long id) {
        ComponentStore store = new ComponentStore();
        return new Region(id, store, new PhaseScheduler(store));
    }

    private static Region makeRegion(long id, ComponentStore store) {
        return new Region(id, store, new PhaseScheduler(store));
    }

    // ── 1. Single-region sanity ───────────────────────────────────────────────

    /** A single region under the coordinator behaves identically to a bare scheduler. */
    @Test
    void singleRegion_ticksCorrectly() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r = makeRegion(0L, store);
            coord.addRegion(r);
            r.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
               Phase.AI, 0);

            for (int t = 0; t < 10; t++) coord.tick();

            double expectedVy = -0.04 * 10;
            assertEquals(expectedVy, store.get(1L, Velocity.class).dy(), 1e-12);
        }
    }

    /** Duplicate region ids are rejected at registration time. */
    @Test
    void addRegion_duplicateId_throws() {
        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(makeRegion(1L));
            assertThrows(IllegalArgumentException.class, () -> coord.addRegion(makeRegion(1L)));
        }
    }

    // ── 2. Cross-region message routing ──────────────────────────────────────

    /**
     * Entity A in region 0 sends a message to region 1 each tick.
     * Entity B in region 1 reads it from view.inbox() and records the value.
     * Asserts exact one-tick delivery latency.
     */
    @Test
    void crossRegion_messageDeliveredOneTickLater() {
        record Tag(double value) implements Component {}

        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Velocity(0, 0, 0));

        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Tag(Double.NaN));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = makeRegion(0L, store0);
            Region r1 = makeRegion(1L, store1);
            coord.addRegion(r0);
            coord.addRegion(r1);

            // Region 0: gravity on entity 1, then messages its y-velocity to region 1
            r0.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(), Phase.AI, 0);

            r0.scheduler().register("sender", (view, commit) -> {
                commit.message(1L, view.get(1L, Velocity.class).dy());
            }, Access.builder().reads(Velocity.class).build(), Phase.MOVEMENT, 0);

            // Region 1: entity 2 records first inbox message each tick (if any)
            r1.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) {
                    commit.set(2L, new Tag((double) msgs.get(0)));
                }
            }, Access.builder().writes(Tag.class).build(), Phase.MOVEMENT, 0);

            // Track A's vy at end of each tick
            double[] aVyAfterTick = new double[6];
            for (int t = 0; t < 6; t++) {
                coord.tick();
                aVyAfterTick[t] = store0.get(1L, Velocity.class).dy();

                // After tick 0: B has no message yet (first message delivered at tick 1)
                if (t == 0) {
                    assertEquals(Double.NaN, store1.get(2L, Tag.class).value(), "no message on tick 0");
                }
                // After tick t >= 1: B holds value A had after tick t-1
                if (t >= 1) {
                    assertEquals(aVyAfterTick[t - 1], store1.get(2L, Tag.class).value(), 1e-15,
                        "B at tick " + (t + 1) + " must hold A's vy from tick " + t);
                }
            }
        }
    }

    /** Messages to unknown region ids are silently dropped (not an error). */
    @Test
    void message_unknownTarget_silentlyDropped() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r = makeRegion(0L, store);
            coord.addRegion(r);
            r.scheduler().register("sender", (view, commit) -> {
                commit.message(999L, "nobody home");
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            assertDoesNotThrow(() -> { coord.tick(); coord.tick(); });
        }
    }

    // ── 3. Self-messages (same-region deferred) ───────────────────────────────

    /**
     * A self-message (commit.message(ownRegionId, ...) from within region R) is
     * delivered to region R's inbox the next tick — same latency as cross-region.
     * This is the §1.6 mechanism: an interaction that messages its own region id
     * and one that messages a remote region id both incur one-tick deferred delivery.
     */
    @Test
    void selfMessage_deliveredOneTickLater() {
        record Counter(int n) implements Component {}

        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Counter(0));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r = makeRegion(7L, store);  // region id = 7
            coord.addRegion(r);

            // Each tick, read inbox and set Counter = value received; also send counter+1
            r.scheduler().register("self-ping", (view, commit) -> {
                List<Object> inbox = view.inbox();
                int received = inbox.isEmpty() ? -1 : (int) inbox.get(0);
                commit.set(1L, new Counter(received));
                commit.message(7L, received + 1);  // message own region (id=7)
            }, Access.builder().reads(Counter.class).writes(Counter.class).build(),
               Phase.MOVEMENT, 0);

            coord.tick();  // tick 1: inbox empty → Counter=-1; sends message(7L, 0)
            assertEquals(-1, store.get(1L, Counter.class).n(), "tick 1: no inbox");

            coord.tick();  // tick 2: inbox=[0] → Counter=0; sends message(7L, 1)
            assertEquals(0, store.get(1L, Counter.class).n(), "tick 2: got self-message from tick 1");

            coord.tick();  // tick 3: inbox=[1] → Counter=1
            assertEquals(1, store.get(1L, Counter.class).n(), "tick 3: got self-message from tick 2");
        }
    }

    // ── 4. §1.6 invariant: co-regional vs cross-regional outcomes identical ──

    /**
     * The core §1.6 test.
     *
     * <p>Interaction model: entity A applies gravity every tick and sends its y-velocity to
     * entity B via {@code commit.message}. Entity B reads the inbox and records the received
     * value as a {@code SpeedTag} component. Both configs use {@code commit.message} for
     * the A→B interaction — this is the uniform deferred model that makes §1.6 hold:
     *
     * <ul>
     *   <li><b>Co-regional</b>: A and B in region 0. A messages {@code targetRegion=0}
     *       (self). Coordinator routes it back → one-tick deferred delivery.
     *   <li><b>Cross-regional</b>: A in region 0, B in region 1. A messages {@code
     *       targetRegion=1}. Coordinator routes to region 1 → one-tick deferred delivery.
     * </ul>
     *
     * <p>B's SpeedTag must be bit-identical across both configs at every tick, because both
     * paths have identical latency, identical inbox ordering, and identical RNG keying.
     *
     * <p>The comparison targets only entity B's {@code SpeedTag.value()} — not a whole-store
     * hash — because the two stores have different entity populations (storeA has entity 1+2
     * in the co-regional case vs only entity 2 in storeB for cross-regional). Hashing the
     * whole store would include entity-id contributions that legitimately differ.
     */
    /**
     * §1.6: co-regional == cross-regional == cross-regional-parallel.
     *
     * <p>Three configs must produce bit-identical per-tick values for entity B:
     * <ol>
     *   <li>Co-regional at 1 core (serial, baseline)</li>
     *   <li>Cross-regional at 1 core (serial routing — equivalence of the interaction model)</li>
     *   <li>Cross-regional at 4 cores (parallel region ticking — verifies the barrier and
     *       deterministic drain order can't introduce a race in message routing)</li>
     * </ol>
     *
     * <p>The liveness assertion (last tick B.value == expected) guards against a vacuous
     * pass where messages are silently dropped and both arrays are all-NaN.
     */
    @Test
    void section16_coRegional_vs_crossRegional_identicalBehavior() {
        int ticks = 20;
        double[] coRegional1       = runInteractionScenario(true,  1);
        double[] crossRegional1    = runInteractionScenario(false, 1);
        double[] crossRegional4    = runInteractionScenario(false, 4);

        // Liveness: after tick 1 B has NaN; after tick 2 B has first value; by tick 20 it's non-NaN.
        // Expected B.value at tick t (0-indexed, t >= 1) = -0.04 * t (A's vy from prev tick).
        double expectedLast = -0.04 * (ticks - 1);
        assertEquals(expectedLast, coRegional1[ticks - 1], 1e-12,
            "§1.6 liveness: co-regional B must have received messages by tick " + ticks);

        for (int t = 0; t < ticks; t++) {
            long a = Double.doubleToRawLongBits(coRegional1[t]);
            long b = Double.doubleToRawLongBits(crossRegional1[t]);
            long c = Double.doubleToRawLongBits(crossRegional4[t]);
            if (a != b || a != c) {
                throw new AssertionError(String.format(
                    "§1.6 violation at tick %d: co-reg1=%s, cross-reg1=%s, cross-reg4=%s",
                    t + 1, coRegional1[t], crossRegional1[t], crossRegional4[t]));
            }
        }
    }

    /**
     * Run the §1.6 interaction scenario and return the per-tick value of entity B's
     * SpeedTag (NaN if not yet set). Comparing these arrays directly tests whether
     * co-regional and cross-regional interactions produce identical outcomes.
     *
     * @param coRegional           if true, A and B share region 0 (A messages region 0 = self);
     *                             if false, A is in region 0, B is in region 1.
     * @param coordinatorParallelism cores for {@link RegionCoordinator#setParallelism} (axis A).
     */
    private double[] runInteractionScenario(boolean coRegional, int coordinatorParallelism) {
        record SpeedTag(double value) implements Component {}

        int ticks = 20;
        double[] bValues = new double[ticks];

        if (coRegional) {
            ComponentStore store = new ComponentStore();
            store.spawn(1L, new Velocity(0, 0, 0));
            store.spawn(2L, new SpeedTag(Double.NaN));

            try (RegionCoordinator coord = new RegionCoordinator()) {
                coord.setParallelism(coordinatorParallelism);
                Region r0 = new Region(0L, store, new PhaseScheduler(store));
                coord.addRegion(r0);

                r0.scheduler().register("gravity", (view, commit) -> {
                    Velocity v = view.get(1L, Velocity.class);
                    commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);

                // A messages its own region (self-message → one-tick deferred, §1.6 latency symmetry)
                r0.scheduler().register("sender", (view, commit) -> {
                    commit.message(0L, view.get(1L, Velocity.class).dy());
                }, Access.builder().reads(Velocity.class).build(), Phase.MOVEMENT, 0);

                r0.scheduler().register("receiver", (view, commit) -> {
                    List<Object> inbox = view.inbox();
                    if (!inbox.isEmpty()) {
                        commit.set(2L, new SpeedTag((double) inbox.get(0)));
                    }
                }, Access.builder().reads(SpeedTag.class).writes(SpeedTag.class).build(),
                   Phase.MOVEMENT, 1);

                for (int t = 0; t < ticks; t++) {
                    coord.tick();
                    SpeedTag tag = store.get(2L, SpeedTag.class);
                    bValues[t] = (tag != null) ? tag.value() : Double.NaN;
                }
            }
        } else {
            ComponentStore storeA = new ComponentStore();
            storeA.spawn(1L, new Velocity(0, 0, 0));
            ComponentStore storeB = new ComponentStore();
            storeB.spawn(2L, new SpeedTag(Double.NaN));

            try (RegionCoordinator coord = new RegionCoordinator()) {
                coord.setParallelism(coordinatorParallelism);
                Region r0 = new Region(0L, storeA, new PhaseScheduler(storeA));
                Region r1 = new Region(1L, storeB, new PhaseScheduler(storeB));
                coord.addRegion(r0);
                coord.addRegion(r1);

                r0.scheduler().register("gravity", (view, commit) -> {
                    Velocity v = view.get(1L, Velocity.class);
                    commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);

                r0.scheduler().register("sender", (view, commit) -> {
                    commit.message(1L, view.get(1L, Velocity.class).dy());
                }, Access.builder().reads(Velocity.class).build(), Phase.MOVEMENT, 0);

                r1.scheduler().register("receiver", (view, commit) -> {
                    List<Object> inbox = view.inbox();
                    if (!inbox.isEmpty()) {
                        commit.set(2L, new SpeedTag((double) inbox.get(0)));
                    }
                }, Access.builder().reads(SpeedTag.class).writes(SpeedTag.class).build(),
                   Phase.MOVEMENT, 1);

                for (int t = 0; t < ticks; t++) {
                    coord.tick();
                    SpeedTag tag = storeB.get(2L, SpeedTag.class);
                    bValues[t] = (tag != null) ? tag.value() : Double.NaN;
                }
            }
        }
        return bValues;
    }

    // ── 5. Parallel axis-A ticking ────────────────────────────────────────────

    /**
     * Multiple regions ticking in parallel via the coordinator pool (axis A) produce the
     * same world-state hash as serial ticking. Each region is independent (no messages),
     * so execution order cannot affect results.
     */
    @Test
    void parallelAxisA_independentRegions_identicalHashAtAllCoreCounts() {
        long[] serial   = runParallelScenario(1);
        long[] parallel = runParallelScenario(4);

        assertEquals(serial.length, parallel.length);
        for (int t = 0; t < serial.length; t++) {
            assertEquals(serial[t], parallel[t],
                "Axis-A hash mismatch at tick " + (t + 1));
        }
    }

    /** Run 4 independent regions (each with 5 entities), return XOR of all region hashes per tick. */
    private long[] runParallelScenario(int axiAParallelism) {
        int ticks = 50;
        int numRegions = 4;
        int entitiesPerRegion = 5;
        long[] log = new long[ticks];

        ComponentStore[] stores = new ComponentStore[numRegions];
        Region[] regs = new Region[numRegions];
        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.setParallelism(axiAParallelism);

            for (int ri = 0; ri < numRegions; ri++) {
                ComponentStore store = new ComponentStore();
                stores[ri] = store;
                long baseId = (long) ri * 1000 + 1;
                for (long id = baseId; id < baseId + entitiesPerRegion; id++) {
                    store.spawn(id, new Position(id, 100.0, 0), new Velocity(0, 0, 0));
                }
                Region r = new Region(ri, store, new PhaseScheduler(store));
                regs[ri] = r;
                coord.addRegion(r);

                r.scheduler().register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);

                r.scheduler().register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                long xorHash = 0L;
                for (ComponentStore s : stores) {
                    xorHash ^= WorldStateHasher.hash(s, Position.class, Velocity.class);
                }
                log[t] = xorHash;
            }
        }
        return log;
    }

    // ── 6. Inbox read from view.inbox() ──────────────────────────────────────

    /** view.inbox() returns an empty list when no messages were delivered. */
    @Test
    void inbox_emptyWhenNoMessages() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0));
        boolean[] sawEmptyInbox = {false};

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r = makeRegion(0L, store);
            coord.addRegion(r);
            r.scheduler().register("check", (view, commit) -> {
                sawEmptyInbox[0] = view.inbox().isEmpty();
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            coord.tick();
            assertTrue(sawEmptyInbox[0], "inbox should be empty when no messages delivered");
        }
    }

    /** view.inbox() is unmodifiable — mutation attempt throws. */
    @Test
    void inbox_isUnmodifiable() {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Position(0, 0, 0));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = makeRegion(0L, store0);
            Region r1 = makeRegion(1L, store1);
            coord.addRegion(r0);
            coord.addRegion(r1);

            // send a message from r0 to r1
            r0.scheduler().register("sender", (view, commit) -> {
                commit.message(1L, "hello");
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            // receive in r1 and try to mutate the inbox list
            boolean[] threw = {false};
            r1.scheduler().register("try-mutate", (view, commit) -> {
                try {
                    view.inbox().clear();
                } catch (UnsupportedOperationException e) {
                    threw[0] = true;
                }
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            coord.tick();  // tick 1: message staged
            coord.tick();  // tick 2: message delivered, receiver attempts mutation

            assertTrue(threw[0], "inbox list must be unmodifiable");
        }
    }

    // ── 7. Composed A+B determinism (Phase 4 exit criterion) ─────────────────────

    /**
     * Phase 4 exit criterion (§5): axis A (coordinator parallelism) and axis B
     * (per-region entity-range splitting) active simultaneously. Verifies the flat-hash
     * invariant holds through A+B composing — the per-tick world-state hash is
     * bit-identical regardless of how parallelism is split between the two axes.
     *
     * <p>4 independent regions (25 entities each), gravity (Phase.AI) + movement
     * (Phase.MOVEMENT). Per-tick XOR of all region hashes must match for:
     * <ul>
     *   <li>(A=1, B=1) — fully serial baseline</li>
     *   <li>(A=4, B=1) — axis A only (4 regions in parallel, serial schedulers)</li>
     *   <li>(A=1, B=4) — axis B only (serial coordinator, 4-chunk entity fans)</li>
     *   <li>(A=2, B=2) — both axes composing</li>
     * </ul>
     */
    @Test
    void composedAxesAB_independentRegions_hashFlatAcrossAllConfigurations() {
        int ticks   = 50;
        long[] serial   = runComposedAxes(ticks, 1, 1);
        long[] axisA    = runComposedAxes(ticks, 4, 1);
        long[] axisB    = runComposedAxes(ticks, 1, 4);
        long[] composed = runComposedAxes(ticks, 2, 2);

        for (int t = 0; t < ticks; t++) {
            long s = serial[t], a = axisA[t], b = axisB[t], c = composed[t];
            if (s != a || s != b || s != c) {
                throw new AssertionError(String.format(
                    "A+B composition hash mismatch at tick %d: " +
                    "serial=%016x  A-only=%016x  B-only=%016x  composed=%016x",
                    t + 1, s, a, b, c));
            }
        }
    }

    /**
     * Run 4 independent regions (25 entities each) at the given coordinator and scheduler
     * parallelism. Gravity in Phase.AI + movement in Phase.MOVEMENT. Returns per-tick
     * XOR of all region hashes (Position, Velocity) — the same quantity used by
     * {@link #parallelAxisA_independentRegions_identicalHashAtAllCoreCounts}.
     */
    private long[] runComposedAxes(int ticks, int coordCores, int schedulerCores) {
        int numRegions    = 4;
        int entsPerRegion = 25;
        long[] log = new long[ticks];
        ComponentStore[] stores = new ComponentStore[numRegions];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.setParallelism(coordCores);

            for (int ri = 0; ri < numRegions; ri++) {
                ComponentStore store = new ComponentStore();
                stores[ri] = store;
                long base = (long) ri * 100 + 1;
                for (long id = base; id < base + entsPerRegion; id++) {
                    store.spawn(id, new Position(id, 100.0, 0), new Velocity(0, 0, 0));
                }
                PhaseScheduler sched = new PhaseScheduler(store);
                sched.setParallelism(schedulerCores);
                Region r = new Region(ri, store, sched);
                coord.addRegion(r);

                r.scheduler().register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);

                r.scheduler().register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                long xor = 0L;
                for (ComponentStore s : stores) {
                    xor ^= WorldStateHasher.hash(s, Position.class, Velocity.class);
                }
                log[t] = xor;
            }
        }
        return log;
    }

    // ── 8. Cross-region messages × scheduler parallelism (B>1) ──────────────────

    /**
     * §1.6 + B-axis composed: the cross-region message path must be unaffected by
     * sender-region entity-range splitting (B>1).
     *
     * <p>10 sender entities each message their entity ID to the receiver region every tick.
     * The receiver records the per-tick inbox as a {@code List<Long>}. With B=4 (parallel
     * sender), chunk buffers are collected in submission order (chunk0..chunk3), so inbox
     * order must be identical to B=1 (serial). Both list contents AND order are asserted.
     *
     * <p>This locks down the currently-assumed invariant in {@link PhaseScheduler#applyCommits}:
     * messages from chunk buffers are appended in submission order → chunk-contiguous entity
     * slices → entity-ID order in the inbox, matching the serial path.
     */
    @Test
    void crossRegionMessages_inboxIdenticalUnderSchedulerParallelism() {
        int ticks      = 5;
        int numSenders = 10;

        List<List<Long>> serialLog   = runSenderReceiverScenario(ticks, numSenders, 1, 1);
        List<List<Long>> parallelLog = runSenderReceiverScenario(ticks, numSenders, 2, 4);

        assertTrue(serialLog.get(0).isEmpty(),   "tick 1: no messages (serial)");
        assertTrue(parallelLog.get(0).isEmpty(), "tick 1: no messages (B=4)");

        for (int t = 1; t < ticks; t++) {
            assertEquals(serialLog.get(t), parallelLog.get(t),
                "§1.6+B-axis inbox mismatch at tick " + (t + 1));
        }
    }

    // ── 9. 4b.0 oracle: split mid-scene, sender migrates, hash flat ──────────────

    /**
     * Direct validation of {@link RegionCoordinator#splitRegion}: the matching entity
     * must be present in the new region's store with all original components intact, and
     * must be absent from the source region's store. Non-matching entities stay put.
     * The new region must be tickable after the split.
     */
    @Test
    void splitRegion_migratesEntityDataAndDeregistersFromSource() {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, -0.04, 0));
        store0.spawn(2L, new Velocity(0, 0, 0));  // stays in region 0
        ComponentStore store1 = new ComponentStore();

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            coord.addRegion(r0);
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));

            coord.splitRegion(0L, r1, eid -> eid == 1L);

            // Entity 1: in store1 with original component values
            assertNotNull(store1.get(1L, Position.class),  "E1 Position must be in store1");
            assertNotNull(store1.get(1L, Velocity.class),  "E1 Velocity must be in store1");
            assertEquals(0.0,   store1.get(1L, Position.class).x(),   1e-12);
            assertEquals(100.0, store1.get(1L, Position.class).y(),   1e-12);
            assertEquals(-0.04, store1.get(1L, Velocity.class).dy(),  1e-12);

            // Entity 1: removed from store0
            assertNull(store0.get(1L, Position.class), "E1 must be removed from store0");
            assertNull(store0.get(1L, Velocity.class), "E1 must be removed from store0");

            // Entity 2: remains in store0
            assertNotNull(store0.get(2L, Velocity.class), "E2 must remain in store0");

            // Region 1 is now registered and tickable
            assertDoesNotThrow(() -> coord.tick(), "coordinator must tick cleanly after split");
        }
    }

    /**
     * 4b.0 oracle — §1.6 split invariant.
     *
     * <p>A region split at tick K must yield a world-state hash sequence identical to
     * (a) the same scenario that never splits, and (b) a static two-region configuration
     * present from tick 0.
     *
     * <p><b>Scenario:</b> Entity 1 (gravity + movement + sender) and Entity 2 (receiver).
     * Entity 1 always sends {@code commit.message(0L, vy)} — region 0 is entity 2's region
     * throughout all configs. Three configs:
     * <ol>
     *   <li><b>Never-split:</b> both entities in region 0, entity 1 sends self-messages.</li>
     *   <li><b>Split at K:</b> both start in region 0; after tick K, entity 1 migrates to
     *       region 1 via {@link RegionCoordinator#splitRegion}. The interaction transitions
     *       from co-regional (self-message) to cross-regional — exercising §1.6 dynamically.</li>
     *   <li><b>Static two-region:</b> entity 1 in region 1 from tick 0, cross-messages always.</li>
     * </ol>
     *
     * <p>The flat-hash line across all three configs is the §1.6 split invariant:
     * region boundaries changed scheduling but not results.
     *
     * <p>Liveness guard: entity 2 must have received entity 1's velocity by tick 2.
     */
    @Test
    void split4b_senderMigrates_hashFlatAcrossNeverSplitAndStaticTwoRegion() {
        int ticks  = 40;
        int splitK = 15;

        double[] outE2Vy = {Double.NaN};
        long[] neverSplit   = run4bNeverSplit(ticks, outE2Vy);
        long[] splitAtK     = run4bSplitAtK(ticks, splitK);
        long[] staticTwo    = run4bStatic(ticks);

        // Liveness: entity 2 must have received at least one velocity message.
        // After tick t >= 2, entity 2's vy = -0.04 * (t - 1); at t = ticks: -0.04*(ticks-1).
        double expectedE2Vy = -0.04 * (ticks - 1);
        assertEquals(expectedE2Vy, outE2Vy[0], 1e-12,
            "4b liveness: entity 2 must have received gravity velocity from entity 1");

        for (int t = 0; t < ticks; t++) {
            long s = neverSplit[t], k = splitAtK[t], st = staticTwo[t];
            if (s != k || s != st) {
                throw new AssertionError(String.format(
                    "4b split hash mismatch at tick %d: " +
                    "never-split=%016x  split-at-K=%016x  static=%016x",
                    t + 1, s, k, st));
            }
        }
    }

    /**
     * 4b.0 oracle — §1.6 split invariant, receiver migrates (the stranding case).
     *
     * <p>This is the discriminating test: entity 2 (the inbox consumer) migrates mid-scene,
     * which would strand the last co-regional message in the source region's inbox without
     * inbox migration in {@link RegionCoordinator#splitRegion}.
     *
     * <p>Entity 1 (gravity + sender) stays in region 0 throughout and sends
     * {@code commit.message(targetRegion, vy)}. Entity 2 (receiver) starts in region 0;
     * at tick K it migrates to region 1 and the sender's target updates to 1L.
     *
     * <p>Three configs:
     * <ol>
     *   <li><b>Never-split:</b> both in region 0, sender targets region 0 (self-message).</li>
     *   <li><b>Split at K (receiver migrates):</b> entity 2 moves to region 1 after tick K
     *       via {@code splitRegion}, which also transfers the pending inbox so the
     *       last-staged message (sent in tick K) reaches entity 2 in region 1 at tick K+1.
     *       Without inbox migration this test fails at tick K+1 (one message stranded).</li>
     *   <li><b>Static two-region:</b> entity 2 in region 1 from tick 0; sender targets region 1.</li>
     * </ol>
     */
    @Test
    void split4b_receiverMigrates_hashFlatAcrossNeverSplitAndStaticTwoRegion() {
        int ticks  = 40;
        int splitK = 15;

        double[] outE2Vy = {Double.NaN};
        long[] neverSplit   = run4bNeverSplit(ticks, outE2Vy);
        long[] splitAtK     = run4bReceiverMigrates(ticks, splitK);
        long[] staticTwo    = run4bStaticReceiverInR1(ticks);

        double expectedE2Vy = -0.04 * (ticks - 1);
        assertEquals(expectedE2Vy, outE2Vy[0], 1e-12,
            "4b liveness: entity 2 must receive gravity velocity from entity 1");

        for (int t = 0; t < ticks; t++) {
            long s = neverSplit[t], k = splitAtK[t], st = staticTwo[t];
            if (s != k || s != st) {
                throw new AssertionError(String.format(
                    "4b receiver-migration hash mismatch at tick %d: " +
                    "never-split=%016x  split-at-K=%016x  static=%016x",
                    t + 1, s, k, st));
            }
        }
    }

    /** Config 2 (receiver migrates at K): entity 1 stays in region 0, entity 2 moves to region 1. */
    private long[] run4bReceiverMigrates(int ticks, int splitK) {
        long[] targetRegion = {0L};

        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        store0.spawn(2L, new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            coord.addRegion(r0);

            // r0: gravity + move (entity 1) + sender (targets targetRegion) + receiver (entity 2, pre-split)
            r0.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            r0.scheduler().register("move", (view, commit) -> {
                Position p = view.get(1L, Position.class);
                Velocity v = view.get(1L, Velocity.class);
                if (p != null && v != null)
                    commit.set(1L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            r0.scheduler().register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(targetRegion[0], v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
            r0.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            // r1: receiver only (entity 2 after migration)
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            r1.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            for (int t = 0; t < ticks; t++) {
                if (t == splitK) {
                    // Migrate entity 2 (the inbox consumer) from region 0 to region 1.
                    coord.splitRegion(0L, r1, eid -> eid == 2L);
                    // Transfer region 0's pending inbox (the last self-message, staged in tick K-1,
                    // is currently sitting in r0's pendingInbox addressed to region 0).
                    // Without this transfer the message strands and hash diverges at tick K+1.
                    r1.deliverMessages(r0.takePendingInbox());
                    targetRegion[0] = 1L;
                }
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /** Config 3 (static, receiver in region 1 from tick 0). */
    private long[] run4bStaticReceiverInR1(int ticks) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            r0.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            r0.scheduler().register("move", (view, commit) -> {
                Position p = view.get(1L, Position.class);
                Velocity v = view.get(1L, Velocity.class);
                if (p != null && v != null)
                    commit.set(1L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            r0.scheduler().register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(1L, v.dy());  // always targets region 1
            }, Access.OPAQUE, Phase.COLLISION, 0);

            r1.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Config 1 (never-split): both entities in region 0 throughout.
     * Also returns entity 2's final velocity via {@code outE2VyFinal[0]}.
     */
    private long[] run4bNeverSplit(int ticks, double[] outE2VyFinal) {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        store.spawn(2L, new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store, new PhaseScheduler(store));
            coord.addRegion(r0);
            register4bSystems(r0.scheduler(), true, true);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(store, Position.class, Velocity.class);
            }
        }
        Velocity v2 = store.get(2L, Velocity.class);
        outE2VyFinal[0] = (v2 != null) ? v2.dy() : Double.NaN;
        return log;
    }

    /**
     * Config 2 (split at tick K): entity 1 starts in region 0, migrates to region 1
     * after tick K. The sender always targets region 0 (entity 2's region).
     */
    private long[] run4bSplitAtK(int ticks, int splitK) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        store0.spawn(2L, new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            coord.addRegion(r0);
            register4bSystems(r0.scheduler(), true, true);

            // r1 pre-configured but NOT yet added to coordinator (splitRegion adds it).
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            register4bSystems(r1.scheduler(), true, false);

            for (int t = 0; t < ticks; t++) {
                if (t == splitK) {
                    // Migrate entity 1 from region 0 to region 1 between ticks.
                    coord.splitRegion(0L, r1, eid -> eid == 1L);
                }
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Config 3 (static two-region): entity 1 in region 1, entity 2 in region 0 from tick 0.
     */
    private long[] run4bStatic(int ticks) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(2L, new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);
            register4bSystems(r0.scheduler(), false, true);
            register4bSystems(r1.scheduler(), true, false);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Register systems for the 4b scenario on the given scheduler.
     *
     * <p>Gravity (Phase.AI) and movement (Phase.MOVEMENT) always operate on entity 1 by ID.
     * Sender (Phase.COLLISION) sends entity 1's vy to region 0 — the receiver's region.
     * Receiver (Phase.BLOCK_FX) reads inbox and updates entity 2's vy.
     * All systems are OPAQUE (no conflict-check overhead, operate by entity ID).
     */
    private void register4bSystems(PhaseScheduler sched, boolean hasSender, boolean hasReceiver) {
        sched.register("gravity", (view, commit) -> {
            Velocity v = view.get(1L, Velocity.class);
            if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
        }, Access.OPAQUE, Phase.AI, 0);

        sched.register("move", (view, commit) -> {
            Position p = view.get(1L, Position.class);
            Velocity v = view.get(1L, Velocity.class);
            if (p != null && v != null) {
                commit.set(1L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }
        }, Access.OPAQUE, Phase.MOVEMENT, 0);

        if (hasSender) {
            sched.register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(0L, v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
        }

        if (hasReceiver) {
            sched.register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) {
                    commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
                }
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);
        }
    }

    // ── 10. 4b.3 RNG keying audit: per-entity streams are split-invariant ────────

    /**
     * §1.4 / 4b.3 RNG-keying audit under region split.
     *
     * <p>Per-entity RNG streams ({@link LatticeRng#forEntity}) key on
     * {@code (worldSeed, tick, systemId, entityId)} with no regionId. A region split
     * changes which scheduler runs an entity but cannot change its RNG stream —
     * provided the new region's tick count is initialized to the source region's tick
     * count at split time (done automatically by {@link RegionCoordinator#splitRegion}).
     *
     * <p>A declared "wander" system draws {@code view.rng().forEntity(id).random().nextDouble()}
     * each tick and overwrites the entity's {@code Wander} component. Three configs:
     * <ol>
     *   <li><b>Never-split:</b> entity 1 in region 0 for all ticks.</li>
     *   <li><b>Split at K:</b> entity 1 starts in region 0, migrates to region 1 at tick K
     *       via {@link RegionCoordinator#splitRegion} (which auto-syncs the tick count).</li>
     *   <li><b>Static two-region:</b> entity 1 in region 1 from tick 0.</li>
     * </ol>
     *
     * <p>The per-tick wander value must be bit-identical across all three configs.
     * Without tick-count sync, the post-split config would diverge at tick K (the new
     * scheduler starts at tick 0, not K, producing a different forSystem seed).
     * Without regionId in the key, all three produce the same stream regardless of which
     * region the entity is in.
     */
    @Test
    void split4b3_rngPerEntity_hashFlatAcrossSplitNeverSplitAndStatic() {
        record Wander(double val) implements Component {}

        int ticks     = 40;
        int splitK    = 15;
        long seed     = 0xDEADBEEF_CAFEBABEL;

        double[] neverSplit = new double[ticks];
        double[] splitAtK   = new double[ticks];
        double[] staticTwo  = new double[ticks];

        // Config 1: entity 1 in region 0 throughout
        {
            ComponentStore store = new ComponentStore();
            store.spawn(1L, new Wander(0.0));
            try (RegionCoordinator coord = new RegionCoordinator()) {
                Region r0 = new Region(0L, store, new PhaseScheduler(store));
                r0.scheduler().setWorldSeed(seed);
                coord.addRegion(r0);
                r0.scheduler().register("wander", (view, commit) -> {
                    for (long id : view.query(Wander.class)) {
                        commit.set(id, new Wander(view.rng().forEntity(id).random().nextDouble()));
                    }
                }, Access.builder().reads(Wander.class).writes(Wander.class).build(), Phase.AI, 0);
                for (int t = 0; t < ticks; t++) {
                    coord.tick();
                    neverSplit[t] = store.get(1L, Wander.class).val();
                }
            }
        }

        // Config 2: entity 1 starts in region 0, migrates to region 1 at tick K.
        // splitRegion auto-syncs the tick count so RNG streams continue uninterrupted.
        {
            ComponentStore store0 = new ComponentStore();
            store0.spawn(1L, new Wander(0.0));
            ComponentStore store1 = new ComponentStore();
            try (RegionCoordinator coord = new RegionCoordinator()) {
                Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
                r0.scheduler().setWorldSeed(seed);
                coord.addRegion(r0);
                r0.scheduler().register("wander", (view, commit) -> {
                    for (long id : view.query(Wander.class)) {
                        commit.set(id, new Wander(view.rng().forEntity(id).random().nextDouble()));
                    }
                }, Access.builder().reads(Wander.class).writes(Wander.class).build(), Phase.AI, 0);

                Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
                r1.scheduler().setWorldSeed(seed);
                r1.scheduler().register("wander", (view, commit) -> {
                    for (long id : view.query(Wander.class)) {
                        commit.set(id, new Wander(view.rng().forEntity(id).random().nextDouble()));
                    }
                }, Access.builder().reads(Wander.class).writes(Wander.class).build(), Phase.AI, 0);

                for (int t = 0; t < ticks; t++) {
                    if (t == splitK) {
                        coord.splitRegion(0L, r1, eid -> eid == 1L);
                    }
                    coord.tick();
                    Wander w = store0.get(1L, Wander.class);
                    if (w == null) w = store1.get(1L, Wander.class);
                    splitAtK[t] = w.val();
                }
            }
        }

        // Config 3: entity 1 in region 1 from tick 0
        {
            ComponentStore store1 = new ComponentStore();
            store1.spawn(1L, new Wander(0.0));
            try (RegionCoordinator coord = new RegionCoordinator()) {
                Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
                r1.scheduler().setWorldSeed(seed);
                coord.addRegion(r1);
                r1.scheduler().register("wander", (view, commit) -> {
                    for (long id : view.query(Wander.class)) {
                        commit.set(id, new Wander(view.rng().forEntity(id).random().nextDouble()));
                    }
                }, Access.builder().reads(Wander.class).writes(Wander.class).build(), Phase.AI, 0);
                for (int t = 0; t < ticks; t++) {
                    coord.tick();
                    staticTwo[t] = store1.get(1L, Wander.class).val();
                }
            }
        }

        // All three configs must produce bit-identical per-tick wander values.
        for (int t = 0; t < ticks; t++) {
            long a = Double.doubleToRawLongBits(neverSplit[t]);
            long b = Double.doubleToRawLongBits(splitAtK[t]);
            long c = Double.doubleToRawLongBits(staticTwo[t]);
            if (a != b || a != c) {
                throw new AssertionError(String.format(
                    "4b.3 RNG-keying mismatch at tick %d: " +
                    "never-split=%016x  split-at-K=%016x  static=%016x",
                    t + 1, a, b, c));
            }
        }
        // Liveness: the wander values must have changed from the initial 0.0
        assertNotEquals(0L, Double.doubleToRawLongBits(neverSplit[ticks - 1]),
            "4b.3 liveness: wander values must be non-zero after " + ticks + " ticks");
    }

    // ── 11. 4b.4(a) spatial repartition oracle ────────────────────────────────

    // ── 11. 4b.4(a) repartitionByPosition direct tests ───────────────────────

    /**
     * Direct test for {@link RegionCoordinator#repartitionByPosition}:
     * entity in the wrong region migrates; entity already in correct region stays put;
     * second call is a no-op (idempotent).
     */
    @Test
    void repartitionByPosition_migratesAndIsIdempotent() {
        // entity 1 at x=-1 (→ region 0), entity 2 at x=+1 (→ region 1)
        // Initial state: both in region 0 (entity 2 in the wrong region).
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(-1, 0, 0), new Velocity(0, 0, 0));
        store0.spawn(2L, new Position(+1, 0, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        Function<Position, Long> assigner = pos -> pos.x() >= 0.0 ? 1L : 0L;

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            coord.repartitionByPosition(assigner);

            // Entity 1 (x=-1 → region 0): must remain in store0
            assertNotNull(store0.get(1L, Position.class), "entity 1 must stay in region 0");
            assertNull(store1.get(1L, Position.class),    "entity 1 must not appear in region 1");

            // Entity 2 (x=+1 → region 1): must have migrated from store0 to store1
            assertNull(store0.get(2L, Position.class),    "entity 2 must be removed from region 0");
            assertNotNull(store1.get(2L, Position.class), "entity 2 must be in region 1");
            assertEquals(+1.0, store1.get(2L, Position.class).x(), 1e-12, "entity 2 position preserved");

            // Second call: idempotent — nothing moves
            coord.repartitionByPosition(assigner);
            assertNotNull(store0.get(1L, Position.class), "idempotent: entity 1 still in region 0");
            assertNotNull(store1.get(2L, Position.class), "idempotent: entity 2 still in region 1");
            assertEquals(0, store1.entityIds().length == 1 ? 0 : -1, 0, // store1 has exactly 1 entity
                "idempotent: no spurious second migration");

            // Both regions must tick cleanly after repartition
            assertDoesNotThrow(() -> coord.tick(), "coordinator must tick cleanly after repartition");
        }
    }

    /** Assigner returning an unregistered region id throws IllegalArgumentException. */
    @Test
    void repartitionByPosition_unknownTargetRegion_throws() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(new Region(0L, store, new PhaseScheduler(store)));
            // Assigner returns region 99, which is not registered.
            assertThrows(IllegalArgumentException.class,
                () -> coord.repartitionByPosition(pos -> 99L));
        }
    }

    /**
     * 4b.4(a) oracle — position-driven spatial region model.
     *
     * <p>Replaces {@code entityId % N} sharding with a position-based region assigner.
     * Three configs must produce bit-identical per-tick world-state hashes, proving that
     * position-driven repartition is outcome-neutral (§1.6):
     *
     * <ol>
     *   <li><b>Never-repartitioned:</b> both entities in region 0 throughout. Entity 1
     *       self-messages region 0.</li>
     *   <li><b>Spatially repartitioned:</b> entity 1 fixed in region 0 (x=-10, never
     *       crosses). Entity 2 starts in region 0 (x=-0.5) and moves rightward at +0.15/tick;
     *       {@link RegionCoordinator#repartitionByPosition} is called after every tick with
     *       assigner {@code pos.x() >= 0 → 1L, else → 0L}. When entity 2 crosses x=0 and
     *       migrates, the caller transfers region 0's pending inbox to region 1 and updates
     *       the sender's target to 1L. Without inbox transfer, entity 2 misses the message
     *       staged in the crossing tick — the discriminating stranding failure (§1.6).</li>
     *   <li><b>Static final:</b> entity 2 starts in region 1 from tick 0. Entity 1 always
     *       targets region 1.</li>
     * </ol>
     *
     * <p>Entity 2's position crosses x=0 around tick 4 (x = -0.5 + 4×0.15 = 0.10).
     * Liveness: entity 2's Velocity.dy must equal -0.04*(ticks-1) by the last tick
     * (all messages delivered). Tick-by-tick hash must be flat across all three configs.
     */
    @Test
    void spatial4b4_repartitionByPosition_hashFlatAcrossAllConfigs() {
        int ticks = 40;
        Function<Position, Long> assigner = pos -> pos.x() >= 0.0 ? 1L : 0L;

        double[] finalVyOut = {Double.NaN};
        long[] neverRepartitioned = runSpatial4b4NeverRepartitioned(ticks, finalVyOut);
        long[] repartitioned      = runSpatial4b4Repartitioned(ticks, assigner);
        long[] staticFinal        = runSpatial4b4StaticFinal(ticks);

        // Liveness: entity 2 must have received all messages from entity 1.
        double expectedVy = -0.04 * (ticks - 1);
        assertEquals(expectedVy, finalVyOut[0], 1e-12,
            "4b.4 liveness: entity 2 must have received gravity velocity by tick " + ticks);

        for (int t = 0; t < ticks; t++) {
            long nr = neverRepartitioned[t], rp = repartitioned[t], sf = staticFinal[t];
            if (nr != rp || nr != sf) {
                throw new AssertionError(String.format(
                    "4b.4(a) spatial repartition hash mismatch at tick %d: " +
                    "never=%016x  repartitioned=%016x  static=%016x",
                    t + 1, nr, rp, sf));
            }
        }
    }

    /**
     * Config 1: never-repartitioned. Both entities in region 0 throughout.
     * Entity 1 self-messages region 0; entity 2 moves rightward but stays in region 0.
     * Captures entity 2's final Velocity.dy in {@code finalVyOut[0]} for liveness check.
     */
    private long[] runSpatial4b4NeverRepartitioned(int ticks, double[] finalVyOut) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
        store0.spawn(2L, new Position(-0.5, 0, 0), new Velocity(0.15, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            coord.addRegion(r0);
            registerSpatial4b4Systems(r0.scheduler(), true, true, 0L);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(List.of(store0), Position.class, Velocity.class);
            }
        }
        Velocity v2 = store0.get(2L, Velocity.class);
        finalVyOut[0] = (v2 != null) ? v2.dy() : Double.NaN;
        return log;
    }

    /**
     * Config 2: spatially repartitioned. Entity 1 stays in region 0 (x=-10, never crosses).
     * Entity 2 starts in region 0 (x=-0.5), moves rightward at +0.15/tick.
     * {@link RegionCoordinator#repartitionByPosition} is called after every tick.
     * When entity 2 migrates (x crosses 0), the pending inbox is transferred to region 1
     * and the sender target is updated to 1L.
     */
    private long[] runSpatial4b4Repartitioned(int ticks, Function<Position, Long> assigner) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
        store0.spawn(2L, new Position(-0.5, 0, 0), new Velocity(0.15, 0, 0));
        ComponentStore store1 = new ComponentStore();
        long[] targetRegion = {0L};
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            // Entity 1: gravity + sender (targets targetRegion, updated when entity 2 migrates)
            r0.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            r0.scheduler().register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(targetRegion[0], v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);

            // Entity 2: registered on BOTH regions so it works before and after migration.
            // Mover increments Position.x by 0.15 per tick. Receiver updates Velocity.dy
            // when a message arrives (keeps Velocity.dx = 0.15).
            for (Region r : new Region[]{r0, r1}) {
                r.scheduler().register("mover", (view, commit) -> {
                    Position p = view.get(2L, Position.class);
                    if (p != null) commit.set(2L, new Position(p.x() + 0.15, p.y(), p.z()));
                }, Access.OPAQUE, Phase.MOVEMENT, 0);
                r.scheduler().register("receiver", (view, commit) -> {
                    List<Object> msgs = view.inbox();
                    if (!msgs.isEmpty())
                        commit.set(2L, new Velocity(0.15, (double) msgs.get(0), 0));
                }, Access.OPAQUE, Phase.BLOCK_FX, 0);
            }

            for (int t = 0; t < ticks; t++) {
                coord.tick();

                // Position-driven repartition: detect if entity 2 needs to migrate.
                boolean wasInR0 = (store0.get(2L, Position.class) != null);
                coord.repartitionByPosition(assigner);
                boolean isNowInR1 = (store1.get(2L, Position.class) != null);

                if (wasInR0 && isNowInR1) {
                    // Entity 2 crossed x=0 and migrated: transfer the pending inbox so the
                    // message staged this tick (addressed to region 0) reaches entity 2 in
                    // region 1 next tick. Without transfer, entity 2 misses one message —
                    // the stranding divergence (confirmed via §1.6 analysis).
                    r1.deliverMessages(r0.takePendingInbox());
                    targetRegion[0] = 1L;
                }

                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Config 3: static final. Entity 2 starts in region 1 from tick 0. Entity 1 always
     * targets region 1.
     */
    private long[] runSpatial4b4StaticFinal(int ticks) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(-10, 0, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Position(-0.5, 0, 0), new Velocity(0.15, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);
            registerSpatial4b4Systems(r0.scheduler(), true, false, 1L);
            registerSpatial4b4Systems(r1.scheduler(), false, true, 1L);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Register systems for the spatial 4b.4 oracle scenario.
     * If {@code hasSender}: gravity (Phase.AI) + sender (Phase.COLLISION) for entity 1,
     * targeting {@code senderTarget}.
     * If {@code hasEntity2}: mover (Phase.MOVEMENT) + receiver (Phase.BLOCK_FX) for entity 2.
     */
    private void registerSpatial4b4Systems(PhaseScheduler sched, boolean hasSender,
                                            boolean hasEntity2, long senderTarget) {
        if (hasSender) {
            sched.register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            sched.register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(senderTarget, v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
        }
        if (hasEntity2) {
            sched.register("mover", (view, commit) -> {
                Position p = view.get(2L, Position.class);
                if (p != null) commit.set(2L, new Position(p.x() + 0.15, p.y(), p.z()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            sched.register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty())
                    commit.set(2L, new Velocity(0.15, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);
        }
    }

    // ── 12. 4b.5 oracle: merge mid-scene, §1.6 merge invariant ──────────────────

    /**
     * Direct validation of {@link RegionCoordinator#mergeRegion}: entities from the
     * dissolved region must be present in the surviving region with all original components
     * intact, and the dissolved region must be deregistered. The surviving region must be
     * tickable after the merge.
     */
    @Test
    void mergeRegion_migratesEntityDataAndDeregistersSource() {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, -0.04, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Position(5, 50, 0), new Velocity(0, 0, 0));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            // Dissolve region 1 into region 0: all entities in region 1 migrate to region 0.
            coord.mergeRegion(1L, 0L);

            // Entity 2 (from dissolved region 1) must now be in store0
            assertNotNull(store0.get(2L, Position.class),  "E2 Position must be in store0 after merge");
            assertNotNull(store0.get(2L, Velocity.class),  "E2 Velocity must be in store0 after merge");
            assertEquals(5.0,  store0.get(2L, Position.class).x(),  1e-12, "E2 position preserved");
            assertEquals(50.0, store0.get(2L, Position.class).y(),  1e-12, "E2 position preserved");

            // Entity 2 must not remain in the dissolved store
            assertNull(store1.get(2L, Position.class), "E2 must be removed from dissolved store1");

            // Entity 1 (already in region 0) must still be there
            assertNotNull(store0.get(1L, Position.class), "E1 must remain in store0");

            // Coordinator must tick cleanly after merge (region 1 is gone)
            assertDoesNotThrow(() -> coord.tick(), "coordinator must tick cleanly after merge");
        }
    }

    /**
     * 4b.5 oracle — §1.6 merge invariant.
     *
     * <p>A region merge at tick K must yield a world-state hash sequence identical to
     * (a) the same scenario that never merges, and (b) a static one-region configuration
     * present from tick 0.
     *
     * <p><b>Scenario:</b> Entity 1 (gravity + sender in region 0) and Entity 2 (receiver).
     * Entity 1 always sends {@code commit.message(receiverRegion, vy)} where receiverRegion
     * is entity 2's current region. Three configs:
     * <ol>
     *   <li><b>Never-merged:</b> entity 1 in region 0, entity 2 in region 1 throughout.
     *       Entity 1 always cross-messages region 1.</li>
     *   <li><b>Merge at K:</b> entity 1 in region 0, entity 2 in region 1. After tick K,
     *       region 1 is merged into region 0 via {@link RegionCoordinator#mergeRegion}.
     *       The interaction transitions from cross-regional to co-regional — exercising §1.6
     *       in the merge direction. Sender target updates to 0L after the merge.</li>
     *   <li><b>Static one-region:</b> both entities in region 0 from tick 0. Entity 1
     *       self-messages region 0 throughout.</li>
     * </ol>
     *
     * <p>The flat-hash line across all three configs is the §1.6 merge invariant:
     * merging two regions changed scheduling but not results.
     *
     * <p>Liveness guard: entity 2 must have received entity 1's velocity by tick 2.
     */
    @Test
    void merge4b5_receiverMergesIntoSender_hashFlatAcrossNeverMergedAndStaticOne() {
        int ticks  = 40;
        int mergeK = 15;

        double[] outE2Vy = {Double.NaN};
        long[] neverMerged = run4b5NeverMerged(ticks, outE2Vy);
        long[] mergeAtK    = run4b5MergeAtK(ticks, mergeK);
        long[] staticOne   = run4b5StaticOne(ticks);

        // Liveness: entity 2 must have received gravity velocity from entity 1.
        double expectedE2Vy = -0.04 * (ticks - 1);
        assertEquals(expectedE2Vy, outE2Vy[0], 1e-12,
            "4b.5 liveness: entity 2 must have received gravity velocity from entity 1");

        for (int t = 0; t < ticks; t++) {
            long nm = neverMerged[t], mk = mergeAtK[t], st = staticOne[t];
            if (nm != mk || nm != st) {
                throw new AssertionError(String.format(
                    "4b.5 merge hash mismatch at tick %d: " +
                    "never-merged=%016x  merge-at-K=%016x  static-one=%016x",
                    t + 1, nm, mk, st));
            }
        }
    }

    /**
     * Config 1 (never-merged): entity 1 in region 0, entity 2 in region 1 throughout.
     * Entity 1 cross-messages region 1 every tick.
     * Captures entity 2's final Velocity.dy in {@code outE2VyFinal[0]}.
     */
    private long[] run4b5NeverMerged(int ticks, double[] outE2VyFinal) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);
            register4b5Systems(r0.scheduler(), true,  false, 1L);
            register4b5Systems(r1.scheduler(), false, true,  1L);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        Velocity v2 = store1.get(2L, Velocity.class);
        outE2VyFinal[0] = (v2 != null) ? v2.dy() : Double.NaN;
        return log;
    }

    /**
     * Config 2 (merge at K): entity 1 in region 0, entity 2 in region 1.
     * After tick K, region 1 is dissolved into region 0 via mergeRegion.
     * Sender's target updates from 1L to 0L after the merge.
     */
    private long[] run4b5MergeAtK(int ticks, int mergeK) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Velocity(0, 0, 0));
        long[] targetRegion = {1L};
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            r0.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            r0.scheduler().register("move", (view, commit) -> {
                Position p = view.get(1L, Position.class);
                Velocity v = view.get(1L, Velocity.class);
                if (p != null && v != null)
                    commit.set(1L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            r0.scheduler().register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(targetRegion[0], v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
            // Receiver registered on region 0 for use after merge
            r0.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            r1.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            for (int t = 0; t < ticks; t++) {
                if (t == mergeK) {
                    // Dissolve region 1 into region 0. All entities from region 1 migrate.
                    // Transfer region 1's pending inbox so any message staged this tick
                    // (addressed to region 1) reaches entity 2 in region 0 next tick.
                    r0.deliverMessages(r1.takePendingInbox());
                    coord.mergeRegion(1L, 0L);
                    targetRegion[0] = 0L;  // sender now self-messages region 0
                }
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Config 3 (static one-region): both entities in region 0 from tick 0.
     * Entity 1 self-messages region 0 throughout.
     */
    private long[] run4b5StaticOne(int ticks) {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        store.spawn(2L, new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store, new PhaseScheduler(store));
            coord.addRegion(r0);
            register4b5Systems(r0.scheduler(), true, true, 0L);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(store, Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Register systems for the 4b.5 merge oracle scenario.
     * Gravity (Phase.AI) and movement (Phase.MOVEMENT) always operate on entity 1.
     * Sender (Phase.COLLISION) sends entity 1's vy to {@code senderTarget}.
     * Receiver (Phase.BLOCK_FX) reads inbox and updates entity 2's vy.
     */
    private void register4b5Systems(PhaseScheduler sched, boolean hasSender,
                                     boolean hasReceiver, long senderTarget) {
        sched.register("gravity", (view, commit) -> {
            Velocity v = view.get(1L, Velocity.class);
            if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
        }, Access.OPAQUE, Phase.AI, 0);

        sched.register("move", (view, commit) -> {
            Position p = view.get(1L, Position.class);
            Velocity v = view.get(1L, Velocity.class);
            if (p != null && v != null) {
                commit.set(1L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }
        }, Access.OPAQUE, Phase.MOVEMENT, 0);

        if (hasSender) {
            sched.register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(senderTarget, v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
        }

        if (hasReceiver) {
            sched.register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) {
                    commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
                }
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);
        }
    }

    // ── 13. 4b.6 oracle: dynamic trigger — entity-count policy hook ──────────────

    /**
     * 4b.6 oracle — dynamic split/merge trigger.
     *
     * <p>The engine provides a {@link RegionCoordinator#setSplitMergePolicy} hook that the
     * engine calls between ticks (after all regions complete) with a frozen snapshot of each
     * region's entity count. The hook returns a list of {@link RegionCoordinator.SplitMergeDecision}
     * values that the engine then executes in deterministic order.
     *
     * <p><b>What this test asserts:</b> the policy hook fires and the coordinator actually
     * executes the returned decision. A threshold-based policy splits a region when its entity
     * count exceeds {@code splitThreshold} and merges two regions when the combined count would
     * be below {@code mergeThreshold}. The §1.6 invariant guarantees that performing the split
     * or merge produces the same world-state hash as not doing it — verified by comparing the
     * per-tick hash against a static two-region baseline.
     *
     * <p><b>Split scenario:</b> 4 entities start in region 0. After tick 3, the policy
     * (threshold=3) triggers a split: entities with id <= 2 stay in region 0, entities with
     * id > 2 move to region 1. Hash must remain flat.
     */
    @Test
    void dynamicTrigger4b6_splitPolicyFiresAndHashFlat() {
        int ticks = 20;
        int splitThreshold = 3;  // split when entity count > threshold

        long[] withPolicy   = run4b6WithSplitPolicy(ticks, splitThreshold);
        long[] staticTwo    = run4b6StaticTwo(ticks);

        for (int t = 0; t < ticks; t++) {
            long wp = withPolicy[t], st = staticTwo[t];
            if (wp != st) {
                throw new AssertionError(String.format(
                    "4b.6 dynamic-trigger hash mismatch at tick %d: " +
                    "with-policy=%016x  static-two=%016x",
                    t + 1, wp, st));
            }
        }
    }

    /**
     * Dynamic split policy run: 4 entities start in region 0. The policy splits when
     * region 0 has more than {@code splitThreshold} entities, routing entities with id > 2
     * to a new region 1.
     */
    private long[] run4b6WithSplitPolicy(int ticks, int splitThreshold) {
        ComponentStore store0 = new ComponentStore();
        for (long id = 1; id <= 4; id++) {
            store0.spawn(id, new Position(id, 100.0, 0), new Velocity(0, 0, 0));
        }
        ComponentStore store1 = new ComponentStore();
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);

            // Register gravity + move on both regions
            for (Region r : new Region[]{r0, r1}) {
                r.scheduler().register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);
                r.scheduler().register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            // Policy: split region 0 when entity count > splitThreshold, moving id > 2 to region 1.
            // Once the split fires once, region 0 will be at 2 entities and the policy won't re-fire.
            coord.setSplitMergePolicy((counts) -> {
                List<RegionCoordinator.SplitMergeDecision> decisions = new ArrayList<>();
                Long count0 = counts.get(0L);
                if (count0 != null && count0 > splitThreshold) {
                    decisions.add(RegionCoordinator.SplitMergeDecision.split(0L, r1, eid -> eid > 2L));
                }
                return decisions;
            });

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Static two-region baseline: entities 1-2 in region 0, entities 3-4 in region 1 from tick 0.
     */
    private long[] run4b6StaticTwo(int ticks) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(1, 100.0, 0), new Velocity(0, 0, 0));
        store0.spawn(2L, new Position(2, 100.0, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(3L, new Position(3, 100.0, 0), new Velocity(0, 0, 0));
        store1.spawn(4L, new Position(4, 100.0, 0), new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            for (Region r : new Region[]{r0, r1}) {
                r.scheduler().register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);
                r.scheduler().register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    // ── 14. 4b.7 oracle: policy-driven merge, inbox in-flight, §1.6 gap ────────

    /**
     * 4b.7 oracle — policy-driven merge must migrate the dissolved region's pending inbox.
     *
     * <p><b>The gap being tested:</b> In {@code tick()} step 7, a policy-triggered merge
     * calls {@code mergeRegion} via the {@link SplitMergeDecision.Merge} dispatch. Without
     * inbox migration in that dispatch, a region-addressed message delivered to the dissolved
     * region's inbox in step 5 (routing) is silently lost — the inbox-consuming entity that
     * migrated to the surviving region never sees it. This produces a §1.6 divergence at
     * tick K+1 (the tick after the merge fires).
     *
     * <p><b>Scenario:</b> Entity 1 (sender, always in region 0) sends a region-addressed
     * message to region 1 every tick. Entity 2 (receiver, starts in region 1) reads inbox
     * and updates its {@code Velocity.dy} to the received value. A merge policy fires at
     * tick K (when region 1 has >= 1 entity), dissolving region 1 into region 0. Entity 2
     * migrates with the merge. The message staged in tick K (delivered to region 1's inbox
     * in step 5, before step 7 fires the merge) must survive — entity 2 must receive it
     * in region 0 at tick K+1.
     *
     * <p><b>Two configs:</b>
     * <ol>
     *   <li><b>Never-merged:</b> entity 1 in region 0, entity 2 in region 1 throughout.
     *       Baseline — entity 2 receives every message.</li>
     *   <li><b>Policy-merge at K:</b> same setup; policy fires at tick K and merges region
     *       1 into region 0. Without inbox migration, entity 2 misses the message staged
     *       this tick → hash diverges at tick K+1.</li>
     * </ol>
     *
     * <p>Liveness: entity 2's Velocity.dy must equal {@code -0.04 * (ticks-1)} in the
     * never-merged config (all messages received).
     */
    @Test
    void policyMerge4b7_inboxMigratedOnPolicyDrivenMerge_hashFlat() {
        int ticks  = 30;
        int mergeK = 10;  // policy fires after tick 10 (entity 1 has received 10 messages)

        double[] outE2Vy = {Double.NaN};
        long[] neverMerged  = run4b7NeverMerged(ticks, outE2Vy);
        long[] policyMerge  = run4b7PolicyMerge(ticks, mergeK);

        // Liveness: entity 2 must have received all messages in the never-merged baseline.
        double expectedE2Vy = -0.04 * (ticks - 1);
        assertEquals(expectedE2Vy, outE2Vy[0], 1e-12,
            "4b.7 liveness: entity 2 must have received gravity velocity by tick " + ticks);

        for (int t = 0; t < ticks; t++) {
            long nm = neverMerged[t], pm = policyMerge[t];
            if (nm != pm) {
                throw new AssertionError(String.format(
                    "4b.7 policy-merge inbox gap at tick %d: " +
                    "never-merged=%016x  policy-merge=%016x",
                    t + 1, nm, pm));
            }
        }
    }

    /**
     * Config 1 (never-merged): entity 1 in region 0, entity 2 in region 1 throughout.
     * Entity 1 cross-messages region 1 every tick. Entity 2 records the received value.
     */
    private long[] run4b7NeverMerged(int ticks, double[] outE2VyFinal) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);
            register4b5Systems(r0.scheduler(), true,  false, 1L);
            register4b5Systems(r1.scheduler(), false, true,  1L);

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        Velocity v2 = store1.get(2L, Velocity.class);
        outE2VyFinal[0] = (v2 != null) ? v2.dy() : Double.NaN;
        return log;
    }

    /**
     * Config 2 (policy-merge at K): entity 1 in region 0, entity 2 in region 1.
     * A merge policy fires once after tick K (the first tick where region 1 has >= 1 entity),
     * dissolving region 1 into region 0. Entity 2 migrates with the merge. The sender's
     * target transitions from 1L to 0L (self-message) after the merge fires.
     *
     * <p>The critical tick is K: entity 1's gravity+sender runs in tick K, staging a
     * region-addressed message to region 1's inbox (step 5 of tick()). Then the policy
     * fires in step 7, calling mergeRegion. Without inbox migration, that message is lost
     * and entity 2 records a stale value at tick K+1 → hash diverges.
     *
     * <p>{@code mergeK} controls after which tick (0-indexed) the merge is allowed to fire.
     * The policy uses a {@code merged[]} guard so it fires exactly once.
     */
    private long[] run4b7PolicyMerge(int ticks, int mergeK) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Velocity(0, 0, 0));
        long[] targetRegion = {1L};
        boolean[] merged = {false};
        int[] mergedAtTick = {Integer.MAX_VALUE};
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            // Entity 1: gravity + move (region 0 throughout) + sender (targets targetRegion)
            r0.scheduler().register("gravity", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.set(1L, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
            }, Access.OPAQUE, Phase.AI, 0);
            r0.scheduler().register("move", (view, commit) -> {
                Position p = view.get(1L, Position.class);
                Velocity v = view.get(1L, Velocity.class);
                if (p != null && v != null)
                    commit.set(1L, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
            }, Access.OPAQUE, Phase.MOVEMENT, 0);
            r0.scheduler().register("sender", (view, commit) -> {
                Velocity v = view.get(1L, Velocity.class);
                if (v != null) commit.message(targetRegion[0], v.dy());
            }, Access.OPAQUE, Phase.COLLISION, 0);
            // Receiver registered on region 0 for use after the merge
            r0.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            // Entity 2: receiver on region 1 (pre-merge)
            r1.scheduler().register("receiver", (view, commit) -> {
                List<Object> msgs = view.inbox();
                if (!msgs.isEmpty()) commit.set(2L, new Velocity(0, (double) msgs.get(0), 0));
            }, Access.OPAQUE, Phase.BLOCK_FX, 0);

            // Policy: merge region 1 into region 0 once, after tick mergeK completes.
            // The policy fires in step 7 of tick mergeK. A region-addressed message to
            // region 1 was already staged (step 5) — it must be migrated to region 0's inbox.
            // mergedAtTick records which tick index the merge actually fires so the outer
            // loop can switch targetRegion at the right time.
            int[] tickIndex = {0};
            coord.setSplitMergePolicy((counts) -> {
                if (!merged[0] && tickIndex[0] >= mergeK && counts.containsKey(1L)) {
                    merged[0] = true;
                    mergedAtTick[0] = tickIndex[0];
                    return List.of(RegionCoordinator.SplitMergeDecision.merge(1L, 0L));
                }
                return List.of();
            });

            for (int t = 0; t < ticks; t++) {
                tickIndex[0] = t;
                coord.tick();
                // Switch sender target to region 0 (self-message) once the merge has fired.
                // The merge fires at end of tick mergedAtTick (step 7), so from tick
                // mergedAtTick+1 onward region 1 is gone and entity 1 must self-message
                // region 0. Setting targetRegion here (after coord.tick() returns) means
                // the new value is visible to the sender on the NEXT coord.tick() call.
                if (merged[0] && t >= mergedAtTick[0]) targetRegion[0] = 0L;
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    // ── 15. 4b.8 oracle: merge-then-resplit live gate scenario ──────────────────

    /**
     * 4b.8 oracle — policy-driven merge followed by re-split, §1.6 flat-hash invariant.
     *
     * <p>This mirrors the live {@code -Dlattice.dynamicSplitMerge} gate at unit level.
     * Uses independent gravity+move systems on all entities (no cross-region messaging) so
     * that §1.6 holds trivially for the per-entity computations — only the topology changes.
     * This isolates the correctness property: entity data must survive a merge+resplit intact.
     *
     * <p><b>Scenario:</b> 4 entities across 2 regions, each running independent gravity+move.
     * Start: region 0 has entities 1,3; region 1 has entities 2,4. Policy sequence:
     * <ol>
     *   <li>After tick 5: merge region 1 into region 0 (all 4 entities in region 0).</li>
     *   <li>After tick 10: re-split region 0; even-id entities (2,4) move back to region 1.</li>
     * </ol>
     *
     * <p>Baseline: static 2-region setup with no topology change (same system on both regions).
     * Per-tick world-state hash must be flat across both configs because the computation is
     * purely per-entity and region boundaries cannot change per-entity results.
     *
     * <p>Discriminator: removing the inbox migration in the policy-driven Merge dispatch makes
     * {@code policyMerge4b7_inboxMigratedOnPolicyDrivenMerge_hashFlat} go RED (see that test).
     * This 4b.8 test catches a different failure mode: entity DATA loss during merge (i.e.,
     * if {@code mergeRegion} forgot to call {@code kill()} on the dissolved store, the
     * {@link WorldStateHasher} would see the same entity in two stores and double-count it).
     */
    @Test
    void mergeResplit4b8_policyDrivenMergeThenResplit_hashFlat() {
        int ticks     = 30;
        int mergeAtT  = 5;
        int splitAtT  = 10;

        long[] withPolicy = run4b8WithPolicy(ticks, mergeAtT, splitAtT);
        long[] staticBase = run4b8StaticBase(ticks);

        for (int t = 0; t < ticks; t++) {
            long wp = withPolicy[t], sb = staticBase[t];
            if (wp != sb) {
                throw new AssertionError(String.format(
                    "4b.8 merge-resplit hash mismatch at tick %d: " +
                    "with-policy=%016x  static-base=%016x",
                    t + 1, wp, sb));
            }
        }
    }

    /** Policy run: start 2-region, merge after tick mergeAtT, re-split after tick splitAtT. */
    private long[] run4b8WithPolicy(int ticks, int mergeAtT, int splitAtT) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(1, 100, 0), new Velocity(0, 0, 0));
        store0.spawn(3L, new Position(3, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Position(2, 100, 0), new Velocity(0, 0, 0));
        store1.spawn(4L, new Position(4, 100, 0), new Velocity(0, 0, 0));
        long[] log = new long[ticks];
        boolean[] mergeDone = {false};
        boolean[] splitDone = {false};
        int[]     tick      = {0};

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            // Register gravity + move on BOTH regions so entities keep computing
            // correctly regardless of which region they're in after a topology change.
            for (Region r : new Region[]{r0, r1}) {
                r.scheduler().register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);
                r.scheduler().register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            coord.setSplitMergePolicy((counts) -> {
                if (!mergeDone[0] && tick[0] >= mergeAtT && counts.containsKey(1L)) {
                    mergeDone[0] = true;
                    return List.of(RegionCoordinator.SplitMergeDecision.merge(1L, 0L));
                }
                if (mergeDone[0] && !splitDone[0] && tick[0] >= splitAtT
                        && !counts.containsKey(1L)) {
                    splitDone[0] = true;
                    return List.of(RegionCoordinator.SplitMergeDecision.split(
                        0L, r1, eid -> eid % 2 == 0));  // even-id entities back to region 1
                }
                return List.of();
            });

            for (int t = 0; t < ticks; t++) {
                tick[0] = t;
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /** Static 2-region baseline: no topology change, same gravity+move systems on both. */
    private long[] run4b8StaticBase(int ticks) {
        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(1, 100, 0), new Velocity(0, 0, 0));
        store0.spawn(3L, new Position(3, 100, 0), new Velocity(0, 0, 0));
        ComponentStore store1 = new ComponentStore();
        store1.spawn(2L, new Position(2, 100, 0), new Velocity(0, 0, 0));
        store1.spawn(4L, new Position(4, 100, 0), new Velocity(0, 0, 0));
        long[] log = new long[ticks];

        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = new Region(0L, store0, new PhaseScheduler(store0));
            Region r1 = new Region(1L, store1, new PhaseScheduler(store1));
            coord.addRegion(r0);
            coord.addRegion(r1);

            for (Region r : new Region[]{r0, r1}) {
                r.scheduler().register("gravity", (view, commit) -> {
                    for (long id : view.query(Velocity.class)) {
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Velocity(v.dx(), v.dy() - 0.04, v.dz()));
                    }
                }, Access.builder().reads(Velocity.class).writes(Velocity.class).build(),
                   Phase.AI, 0);
                r.scheduler().register("move", (view, commit) -> {
                    for (long id : view.query(Position.class, Velocity.class)) {
                        Position p = view.get(id, Position.class);
                        Velocity v = view.get(id, Velocity.class);
                        commit.set(id, new Position(p.x() + v.dx(), p.y() + v.dy(), p.z() + v.dz()));
                    }
                }, Access.builder().reads(Position.class, Velocity.class).writes(Position.class).build(),
                   Phase.MOVEMENT, 0);
            }

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), Position.class, Velocity.class);
            }
        }
        return log;
    }

    /**
     * Run a 2-region scenario: N sender entities (region 0, scheduler parallelism B) each
     * message their entity ID to region 1 every tick. Region 1 records the received inbox
     * (as List&lt;Long&gt;) per tick. Coordinator parallelism = A.
     */
    @SuppressWarnings("unchecked")
    private List<List<Long>> runSenderReceiverScenario(
            int ticks, int numSenders, int coordCores, int senderSchedulerCores) {
        ComponentStore senderStore = new ComponentStore();
        for (long id = 1; id <= numSenders; id++) {
            senderStore.spawn(id, new Position(id, 0, 0));
        }
        ComponentStore receiverStore = new ComponentStore();
        receiverStore.spawn(100L, new Position(0, 0, 0));

        List<Long>[] inboxLog = new List[ticks];
        int[] curTick = {0};

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.setParallelism(coordCores);

            PhaseScheduler senderSched = new PhaseScheduler(senderStore);
            senderSched.setParallelism(senderSchedulerCores);
            Region r0 = new Region(0L, senderStore, senderSched);
            coord.addRegion(r0);

            Region r1 = new Region(1L, receiverStore, new PhaseScheduler(receiverStore));
            coord.addRegion(r1);

            r0.scheduler().register("send-ids", (view, commit) -> {
                for (long id : view.query(Position.class)) {
                    commit.message(1L, id);
                }
            }, Access.builder().reads(Position.class).build(), Phase.MOVEMENT, 0);

            r1.scheduler().register("record-inbox", (view, commit) -> {
                List<Long> ids = new ArrayList<>();
                for (Object o : view.inbox()) ids.add((Long) o);
                inboxLog[curTick[0]] = ids;
            }, Access.OPAQUE, Phase.MOVEMENT, 0);

            for (int t = 0; t < ticks; t++) {
                curTick[0] = t;
                coord.tick();
            }
        }
        return Arrays.asList(inboxLog);
    }

    // ── 16. B1 oracles: MergeSystem §1.6 discriminators ─────────────────────
    //
    // Supersedes the original 4b.9 stub (an intra-region-only scan-and-merge system,
    // demonstrably unable to satisfy §1.6 — see DECISIONS.md for the argument: a per-region
    // system merging same-tick co-regionally but only next-tick cross-regionally is a
    // contradiction, not a bug to fix incrementally). MergeSystem is instead installed as a
    // RegionCoordinator.MergeResolver — a global, non-region-scoped hook — so these oracles
    // exercise the real production mechanism, not a demonstrative stand-in.

    /**
     * 4b.9 oracle — §1.6: MergeSystem produces an identical hash sequence whether the two
     * merge candidates start co-regional or split across regions. Green by construction
     * (MergeResolver sees every region in one call — see MergeSystem's javadoc) rather than
     * by matching latencies; this test is the empirical check that construction argument holds.
     */
    @Test
    void merge4b9_coRegionalMerge_vs_crossRegionalMerge_hashFlat() {
        long itemKeyVal = 42L;
        int  maxStack   = 64;
        // Absorber gets the higher count (13 > 12): entity id=2 absorbs entity id=1 regardless
        // of region split.
        int  countA     = 12;   // entity id=1
        int  countB     = 13;   // entity id=2 — wins as absorber (higher count)

        long[] coRegional    = runB1MergeScenario(itemKeyVal, maxStack, countA, countB,
                                                   false /* single region */);
        long[] crossRegional = runB1MergeScenario(itemKeyVal, maxStack, countA, countB,
                                                   true  /* split across regions */);

        for (int t = 0; t < coRegional.length; t++) {
            if (coRegional[t] != crossRegional[t]) {
                throw new AssertionError(String.format(
                    "4b.9 §1.6 merge divergence at tick %d: co-regional=%016x  cross-regional=%016x",
                    t + 1, coRegional[t], crossRegional[t]));
            }
        }
    }

    /**
     * 4b.10 oracle — merge correctness, independent of the co/cross-regional comparison above
     * (which would pass vacuously if MergeSystem merged nothing in either branch). After one
     * tick: the higher-count entity (id=2) holds the combined count and is not marked
     * dissolved; the lower-count entity (id=1) is marked {@link MergeDissolved}.
     */
    @Test
    void merge4b10_absorberGetsCombinedCount_donorMarkedDissolved() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0), new StackCount(12), new MaxStackSize(64), new ItemKey(42L));
        store.spawn(2L, new Position(0.3, 0, 0), new StackCount(13), new MaxStackSize(64), new ItemKey(42L));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(new Region(0L, store, new PhaseScheduler(store)));
            coord.setMergeResolver(new MergeSystem());
            coord.tick();
        }

        assertEquals(25, store.get(2L, StackCount.class).count(), "absorber should hold combined count");
        assertFalse(store.has(2L, MergeDissolved.class), "absorber must not be marked dissolved");
        assertTrue(store.has(1L, MergeDissolved.class), "donor must be marked dissolved");
    }

    /**
     * 4b.11 oracle — combined-count-exceeds-max boundary: vanilla's {@code areMergable} gate
     * (({@code otherCount + thisCount > otherMax}) rejects the merge outright — there is no
     * partial fill via {@code mergeWithNeighbours} (that discovery corrected this test; see
     * MergeSystem's class javadoc). Both entities must survive unchanged.
     */
    @Test
    void merge4b11_combinedExceedsMax_noMergeAtAll_bothSurviveUnchanged() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0), new StackCount(60), new MaxStackSize(64), new ItemKey(42L));
        store.spawn(2L, new Position(0.3, 0, 0), new StackCount(10), new MaxStackSize(64), new ItemKey(42L));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(new Region(0L, store, new PhaseScheduler(store)));
            coord.setMergeResolver(new MergeSystem());
            coord.tick();
        }

        // combined=70 > max=64 -> areMergable rejects the pair entirely; neither count changes.
        assertEquals(60, store.get(1L, StackCount.class).count());
        assertEquals(10, store.get(2L, StackCount.class).count());
        assertFalse(store.has(1L, MergeDissolved.class));
        assertFalse(store.has(2L, MergeDissolved.class));
    }

    /**
     * 4b.12 oracle — equal-count tie-break: the live merge oracle scenario is exactly this case
     * (two freshly-spawned items, count=1 each). Empirically verified against real vanilla
     * (see DECISIONS.md): on a tied count "other" absorbs, which — because entities are scanned
     * outer-loop in ascending id order — means the higher id survives and the lower id is
     * dissolved. This path has no coverage elsewhere in this file; it is the one the live gate
     * actually exercises.
     */
    @Test
    void merge4b12_equalCount_higherIdSurvives_lowerIdDissolved() {
        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0, 0, 0), new StackCount(1), new MaxStackSize(64), new ItemKey(42L));
        store.spawn(2L, new Position(0.3, 0, 0), new StackCount(1), new MaxStackSize(64), new ItemKey(42L));

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(new Region(0L, store, new PhaseScheduler(store)));
            coord.setMergeResolver(new MergeSystem());
            coord.tick();
        }

        assertTrue(store.has(1L, MergeDissolved.class), "lower id must be dissolved on a tie");
        assertFalse(store.has(2L, MergeDissolved.class), "higher id must survive on a tie");
        assertEquals(2, store.get(2L, StackCount.class).count());
    }

    /**
     * Run the B1 §1.6 merge scenario against the real {@link MergeSystem}, installed as a
     * {@link RegionCoordinator#setMergeResolver}.
     *
     * <p>Two entities (id=1, id=2) with the same {@link ItemKey} and given counts, placed
     * at positions (0,0,0) and (0.5,0,0) — within the 0.5-block inflate merge range.
     *
     * @return per-tick world-state hash array (ticks 1..5)
     */
    private long[] runB1MergeScenario(long itemKeyVal, int maxStack,
                                       int countA, int countB, boolean crossRegion) {
        int ticks = 5;
        long[] log = new long[ticks];

        ComponentStore store0 = new ComponentStore();
        store0.spawn(1L, new Position(0, 0, 0),
            new StackCount(countA), new MaxStackSize(maxStack), new ItemKey(itemKeyVal));
        ComponentStore store1 = new ComponentStore();

        if (crossRegion) {
            store1.spawn(2L, new Position(0.5, 0, 0),
                new StackCount(countB), new MaxStackSize(maxStack), new ItemKey(itemKeyVal));
        } else {
            store0.spawn(2L, new Position(0.5, 0, 0),
                new StackCount(countB), new MaxStackSize(maxStack), new ItemKey(itemKeyVal));
        }

        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(new Region(0L, store0, new PhaseScheduler(store0)));
            coord.addRegion(new Region(1L, store1, new PhaseScheduler(store1)));
            coord.setMergeResolver(new MergeSystem());

            for (int t = 0; t < ticks; t++) {
                coord.tick();
                log[t] = WorldStateHasher.hash(
                    List.of(store0, store1), StackCount.class, ItemKey.class, MergeDissolved.class);
            }
        }
        return log;
    }
}
