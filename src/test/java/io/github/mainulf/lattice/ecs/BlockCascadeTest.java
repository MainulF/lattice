package io.github.mainulf.lattice.ecs;

import io.github.mainulf.lattice.demomods.ConnectedComponentPartitioner;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 6 oracle (4b.0 method): block-update firing order is a deterministic function
 * of block position, not entity ID.
 *
 * <p>Discriminating scenario: four source entities carry {@link BlockPos} with x-coordinates
 * {1,2,3,4} assigned to entity IDs {20,40,10,30} — deliberately mismatched so that entity-ID
 * order and position order produce different last writers to the shared target entity 99
 * ({@link HeatLevel}).
 *
 * <ul>
 *   <li>Position-sorted (ascending x): writes HeatLevel(1,2,3,4) in that order → last = 4.
 *   <li>Entity-ID sorted (ascending, i.e. store's natural query order): writes in order
 *       x=3,x=1,x=4,x=2 (entities 10,20,30,40) → last = 2.
 * </ul>
 *
 * <p>The golden-value assertion {@code HeatLevel == 4} fails for the right behavioral reason
 * if {@link BlockFxSystem} omits the position sort (fail-first confirmation of the oracle).
 */
class BlockCascadeTest {

    /** Spawn source entities with intentionally mismatched IDs and positions. */
    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        store.spawn(10L, new BlockPos(3, 0, 0));  // entity 10 → x=3
        store.spawn(20L, new BlockPos(1, 0, 0));  // entity 20 → x=1
        store.spawn(30L, new BlockPos(4, 0, 0));  // entity 30 → x=4
        store.spawn(40L, new BlockPos(2, 0, 0));  // entity 40 → x=2
        store.spawn(99L, new HeatLevel(0));        // receiver
        return store;
    }

    /**
     * Golden-value oracle: position-sorted drain means x=4 is the last writer → HeatLevel 4.
     *
     * <p>Fail-first confirmation: removing the sort from {@link BlockFxSystem} causes entity-ID
     * sorted processing (entities 10→x=3, 20→x=1, 30→x=4, 40→x=2), giving last write = 2.
     * The assertion {@code value() == 4} then fails for exactly this behavioral reason.
     */
    @Test
    void blockUpdate_firingOrder_positionSortedWins() {
        ComponentStore store = buildStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("block_fx", new BlockFxSystem());
            scheduler.tick();
        }
        assertEquals(4, store.get(99L, HeatLevel.class).value(),
            "Position-sorted firing: highest-x source (x=4) must be last writer");
    }

    /**
     * Determinism oracle: world-state hash is identical at 1, 2, and 4 scheduler cores.
     *
     * <p>BlockFxSystem is opaque → always runs serial regardless of core count; this test
     * documents the invariant and guards against accidental de-opaquing.
     */
    @Test
    void blockUpdate_firingOrder_deterministicAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() {
                return BlockCascadeTest.buildStore();
            }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("block_fx", new BlockFxSystem());
            }

            @Override
            public int ticks() { return 5; }

            @Override
            public List<Class<? extends Component>> hashedComponents() {
                return List.of(HeatLevel.class);
            }
        };

        DeterminismHarness.replay(scenario)
            .at(1).at(2).at(4)
            .assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    /**
     * Message-pipeline oracle (§1.6): block-heat messages staged in MOVEMENT tick 0 are
     * routed by the coordinator and processed in position-sorted inbox order at BLOCK_FX tick 1.
     *
     * <p>Wires {@link BlockHeatMessage} into real engine machinery:
     * {@code HeatEmitterSystem} (declared, MOVEMENT) → {@code commit.message} → coordinator
     * route → region inbox → opaque {@code block_fx} sorts by {@link BlockHeatMessage#sourceX}
     * → {@link HeatLevel} applied last-writer-wins.
     *
     * <p>Fail-first: removing the inbox sort produces {@code HeatLevel = 2} (emitted in entity-ID
     * order: entity 10→x=3, 20→x=1, 30→x=4, 40→x=2; last = 2) rather than 4.
     */
    @Test
    void blockUpdate_messagePipeline_positionSortedWins() {
        ComponentStore store = buildStore();
        PhaseScheduler scheduler = new PhaseScheduler(store);

        // Declared emitter: reads BlockPos, stages one BlockHeatMessage per source entity.
        Access emitterAccess = Access.builder().reads(BlockPos.class).build();
        scheduler.register("heat_emitter", (view, commit) -> {
            for (long id : view.query(BlockPos.class)) {
                BlockPos pos = view.get(id, BlockPos.class);
                commit.message(0L, new BlockHeatMessage(pos.x(), 99L, pos.x()));
            }
        }, emitterAccess, Phase.MOVEMENT, 0);

        // Opaque BLOCK_FX: sort inbox by sourceX before applying — this is the discriminating line.
        scheduler.register("block_fx_msg", (view, commit) -> {
            view.inbox().stream()
                .filter(o -> o instanceof BlockHeatMessage)
                .map(BlockHeatMessage.class::cast)
                .sorted(Comparator.comparingInt(BlockHeatMessage::sourceX))
                .forEach(msg -> commit.set(msg.targetEntityId(), new HeatLevel(msg.heat())));
        }, Access.OPAQUE, Phase.BLOCK_FX, 10);

        Region region = new Region(0L, store, scheduler);
        try (RegionCoordinator coord = new RegionCoordinator()) {
            coord.addRegion(region);
            coord.tick(); // tick 0: emitter stages 4 BlockHeatMessages → coordinator routes to inbox
            coord.tick(); // tick 1: block_fx reads inbox, sorts by sourceX, applies HeatLevel
        }

        assertEquals(4, store.get(99L, HeatLevel.class).value(),
            "Position-sorted inbox: highest sourceX (x=4) must be last writer");
    }

    // ── Cascade sub-phase oracles ─────────────────────────────────────────────

    /**
     * Cascade message type: propagate heat along a chain of entities by ID.
     * Entity {@code targetId} receives {@code heat}; if heat > 0, the cascade handler
     * enqueues the same message for entity {@code targetId + 1} with heat - 1.
     */
    private record HeatWaveMsg(long targetId, int heat) {}

    /** Build a chain store: entity i at BlockPos(i, 0, 0) with HeatLevel(0), for i = lo..hi. */
    private static ComponentStore buildChain(long lo, long hi) {
        ComponentStore store = new ComponentStore();
        for (long i = lo; i <= hi; i++) {
            store.spawn(i, new BlockPos((int) i, 0, 0), new HeatLevel(0));
        }
        return store;
    }

    /**
     * Register the two-system cascade harness: an opaque MOVEMENT trigger that enqueues
     * one {@link HeatWaveMsg} per call to {@code initialTriggers}, and an opaque BLOCK_FX
     * handler that propagates heat along the ID-chain (one hop per cascade sub-phase).
     *
     * @param maxId  entities exist up to this ID; propagation stops here
     */
    private static void registerCascadeSystems(
            PhaseScheduler scheduler,
            List<HeatWaveMsg> initialTriggers,
            long maxId) {
        // MOVEMENT: enqueue initial heat waves (fires every tick — tests are single-tick)
        scheduler.register("cascade_trigger", (view, commit) -> {
            for (HeatWaveMsg msg : initialTriggers) {
                commit.enqueueBlockUpdate(new BlockPos((int) msg.targetId(), 0, 0), msg);
            }
        }, Access.OPAQUE, Phase.MOVEMENT, 0);

        // BLOCK_FX cascade handler: apply heat; enqueue next hop if heat > 0 and within chain
        scheduler.register("cascade_fx", (view, commit) -> {
            view.inbox().stream()
                .filter(o -> o instanceof BlockUpdateEntry e && e.payload() instanceof HeatWaveMsg)
                .map(o -> (BlockUpdateEntry) o)
                .forEach(entry -> {
                    HeatWaveMsg msg = (HeatWaveMsg) entry.payload();
                    commit.set(msg.targetId(), new HeatLevel(msg.heat()));
                    long nextId = msg.targetId() + 1;
                    if (msg.heat() > 0 && nextId <= maxId) {
                        commit.enqueueBlockUpdate(
                            new BlockPos((int) nextId, 0, 0),
                            new HeatWaveMsg(nextId, msg.heat() - 1));
                    }
                });
        }, Access.OPAQUE, Phase.BLOCK_FX, 0);
    }

    /**
     * Multi-hop cascade oracle: a single block update with heat=3 at entity 1 propagates
     * along a 4-entity chain, decrementing by 1 each hop.
     *
     * <p>Cascade sub-phase sequence:
     * <pre>
     *   Sub-phase 0: [HeatWave(id=1, heat=3)] → HeatLevel(3) on e1; enqueue (id=2, heat=2)
     *   Sub-phase 1: [HeatWave(id=2, heat=2)] → HeatLevel(2) on e2; enqueue (id=3, heat=1)
     *   Sub-phase 2: [HeatWave(id=3, heat=1)] → HeatLevel(1) on e3; enqueue (id=4, heat=0)
     *   Sub-phase 3: [HeatWave(id=4, heat=0)] → HeatLevel(0) on e4; heat=0, no further hop
     *   Queue empty — cascade terminates.
     * </pre>
     */
    @Test
    void cascade_multiHop_propagatesCorrectly() {
        ComponentStore store = buildChain(1L, 4L);
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            registerCascadeSystems(scheduler, List.of(new HeatWaveMsg(1L, 3)), 4L);
            scheduler.tick();
        }
        assertEquals(3, store.get(1L, HeatLevel.class).value(), "entity 1 must receive heat 3");
        assertEquals(2, store.get(2L, HeatLevel.class).value(), "entity 2 must receive heat 2");
        assertEquals(1, store.get(3L, HeatLevel.class).value(), "entity 3 must receive heat 1");
        assertEquals(0, store.get(4L, HeatLevel.class).value(), "entity 4 must receive heat 0 (final hop)");
    }

    /**
     * Cascade depth-limit oracle: with {@code maxCascadeDepth=2}, only 2 sub-phases run.
     *
     * <p>Sub-phase sequence (maxDepth=2):
     * <pre>
     *   Sub-phase 0: process (id=1, heat=3) → HeatLevel(3); enqueue (id=2, heat=2)
     *   Sub-phase 1: process (id=2, heat=2) → HeatLevel(2); enqueue (id=3, heat=1)
     *   depth=2=maxCascadeDepth → loop exits; remaining entry (id=3, heat=1) is dropped
     * </pre>
     * Entities 3 and 4 retain their initial HeatLevel(0).
     */
    @Test
    void cascade_depthLimit_stopsAtMax() {
        ComponentStore store = buildChain(1L, 4L);
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setMaxCascadeDepth(2);
            registerCascadeSystems(scheduler, List.of(new HeatWaveMsg(1L, 3)), 4L);
            scheduler.tick();
        }
        assertEquals(3, store.get(1L, HeatLevel.class).value(), "entity 1 processed in sub-phase 0");
        assertEquals(2, store.get(2L, HeatLevel.class).value(), "entity 2 processed in sub-phase 1");
        assertEquals(0, store.get(3L, HeatLevel.class).value(), "entity 3 not reached — depth limit");
        assertEquals(0, store.get(4L, HeatLevel.class).value(), "entity 4 not reached — depth limit");
    }

    /**
     * Partition-hook oracle (§2.5): two independent heat-wave networks processed via a
     * two-partition hook produce an identical world-state hash to the identity (serial)
     * partitioner, and the hash is flat across 1, 2, and 4 cores.
     *
     * <p>Setup: two chains, A = entities 10–12 (trigger at 10, heat=2) and
     * B = entities 20–22 (trigger at 20, heat=2). The hook routes pos.x ≤ 15 → partition A
     * and pos.x > 15 → partition B, allowing them to run concurrently when a pool is active.
     *
     * <p>This oracle verifies:
     * <ol>
     *   <li><b>Result-neutrality</b>: the two-partition result == the identity (serial) result
     *       — partitioning changes scheduling, never outcome (§2.5 invariant).
     *   <li><b>Hash-flat</b>: the two-partition result is identical at 1, 2, and 4 cores,
     *       with parallelism > 1 actually exercising the pool path in the cascade loop.
     * </ol>
     *
     * <p>Proof boundary: result-neutrality holds only when the declared partitioner is valid
     * (truly disjoint networks). The engine cannot detect a lying partitioner — that is the
     * mod's contract, as stated in §2.5.
     */
    @Test
    void cascade_partitionHook_independentNetworks_resultNeutralAndHashFlat() {
        // Two-network partitioner: A = x <= 15, B = x > 15
        BlockUpdatePartitioner twoNetworks = updates -> {
            List<BlockUpdateEntry> netA = new ArrayList<>();
            List<BlockUpdateEntry> netB = new ArrayList<>();
            for (BlockUpdateEntry e : updates) {
                if (e.pos().x() <= 15) netA.add(e);
                else netB.add(e);
            }
            List<List<BlockUpdateEntry>> result = new ArrayList<>();
            if (!netA.isEmpty()) result.add(netA);
            if (!netB.isEmpty()) result.add(netB);
            return result;
        };

        List<HeatWaveMsg> triggers = List.of(
            new HeatWaveMsg(10L, 2),  // network A: 10→2, 11→1, 12→0
            new HeatWaveMsg(20L, 2)   // network B: 20→2, 21→1, 22→0
        );

        // 1. Golden run: identity partitioner at 1 core
        long identityHash = runNetworkScenario(1, BlockUpdatePartitioner.IDENTITY, triggers);

        // 2. Result-neutrality: two-network partitioner at 1 core must give same hash
        long twoNetHash1 = runNetworkScenario(1, twoNetworks, triggers);
        assertEquals(identityHash, twoNetHash1,
            "Two-network partitioner must not change the world-state hash (result-neutrality, §2.5)");

        // 3. Hash-flat across cores with the two-network partitioner (exercises pool path at >1)
        long twoNetHash2 = runNetworkScenario(2, twoNetworks, triggers);
        long twoNetHash4 = runNetworkScenario(4, twoNetworks, triggers);
        assertEquals(identityHash, twoNetHash2,
            "Two-network partitioner hash must be flat at 2 cores");
        assertEquals(identityHash, twoNetHash4,
            "Two-network partitioner hash must be flat at 4 cores");

        // 4. Verify expected heat values (sample the final run at 1 core + identity)
        ComponentStore store = buildNetworkStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            registerCascadeSystems(scheduler, triggers, 22L);
            scheduler.tick();
        }
        assertEquals(2, store.get(10L, HeatLevel.class).value(), "net A: entity 10 → heat 2");
        assertEquals(1, store.get(11L, HeatLevel.class).value(), "net A: entity 11 → heat 1");
        assertEquals(0, store.get(12L, HeatLevel.class).value(), "net A: entity 12 → heat 0");
        assertEquals(2, store.get(20L, HeatLevel.class).value(), "net B: entity 20 → heat 2");
        assertEquals(1, store.get(21L, HeatLevel.class).value(), "net B: entity 21 → heat 1");
        assertEquals(0, store.get(22L, HeatLevel.class).value(), "net B: entity 22 → heat 0");
    }

    private static ComponentStore buildNetworkStore() {
        ComponentStore store = new ComponentStore();
        for (long i = 10L; i <= 12L; i++) store.spawn(i, new BlockPos((int) i, 0, 0), new HeatLevel(0));
        for (long i = 20L; i <= 22L; i++) store.spawn(i, new BlockPos((int) i, 0, 0), new HeatLevel(0));
        return store;
    }

    private static long runNetworkScenario(
            int cores,
            BlockUpdatePartitioner partitioner,
            List<HeatWaveMsg> triggers) {
        ComponentStore store = buildNetworkStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setParallelism(cores);
            scheduler.setBlockUpdatePartitioner(partitioner);
            registerCascadeSystems(scheduler, triggers, 22L);
            scheduler.tick();
            return WorldStateHasher.hash(store, HeatLevel.class);
        }
    }

    /**
     * Graph-topology partition oracle (§2.5): a {@link ConnectedComponentPartitioner} with
     * 1D adjacency (|Δx| ≤ 1, same y/z) auto-detects four independent 2-entity chains and
     * produces four partitions, yielding a result-neutral, hash-flat outcome.
     *
     * <p>Chains: A = {1,2}, B = {10,11}, C = {20,21}, D = {30,31}.
     * Each chain head is triggered with heat=1; the cascade handler propagates one hop to the
     * tail (heat=0). The four chains are not adjacent to each other (Δx ≥ 8 between any
     * cross-chain pair), so the partitioner emits exactly four independent partitions.
     *
     * <p>This oracle verifies:
     * <ol>
     *   <li><b>Result-neutrality</b>: four-partition hash == identity (serial) hash.
     *   <li><b>Hash-flat</b>: identical at 1, 2, and 4 cores with the graph partitioner.
     *   <li><b>Correctness</b>: spot-check that each chain propagates heat as expected.
     * </ol>
     *
     * <p>Demonstrates N > 2 parallel partitions — extending Oracle 6's 2-partition proof.
     */
    @Test
    void cascade_connectedComponents_fourChains_resultNeutralAndHashFlat() {
        ConnectedComponentPartitioner graphPartitioner = new ConnectedComponentPartitioner(
            (a, b) -> a.y() == b.y() && a.z() == b.z() && Math.abs(a.x() - b.x()) <= 1
        );

        List<HeatWaveMsg> triggers = List.of(
            new HeatWaveMsg(1L, 1),
            new HeatWaveMsg(10L, 1),
            new HeatWaveMsg(20L, 1),
            new HeatWaveMsg(30L, 1)
        );

        long identityHash = runFourChainScenario(1, BlockUpdatePartitioner.IDENTITY, triggers);
        long graphHash1   = runFourChainScenario(1, graphPartitioner, triggers);
        long graphHash2   = runFourChainScenario(2, graphPartitioner, triggers);
        long graphHash4   = runFourChainScenario(4, graphPartitioner, triggers);

        assertEquals(identityHash, graphHash1,
            "ConnectedComponentPartitioner must not change the world-state hash (result-neutrality, §2.5)");
        assertEquals(identityHash, graphHash2,
            "Graph partitioner hash must be flat at 2 cores");
        assertEquals(identityHash, graphHash4,
            "Graph partitioner hash must be flat at 4 cores");

        // Spot-check heat values via a plain identity run
        ComponentStore store = buildFourChainStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            registerCascadeSystems(scheduler, triggers, 31L);
            scheduler.tick();
        }
        assertEquals(1, store.get(1L,  HeatLevel.class).value(), "chain A: entity  1 → heat 1");
        assertEquals(0, store.get(2L,  HeatLevel.class).value(), "chain A: entity  2 → heat 0");
        assertEquals(1, store.get(10L, HeatLevel.class).value(), "chain B: entity 10 → heat 1");
        assertEquals(0, store.get(11L, HeatLevel.class).value(), "chain B: entity 11 → heat 0");
        assertEquals(1, store.get(20L, HeatLevel.class).value(), "chain C: entity 20 → heat 1");
        assertEquals(0, store.get(21L, HeatLevel.class).value(), "chain C: entity 21 → heat 0");
        assertEquals(1, store.get(30L, HeatLevel.class).value(), "chain D: entity 30 → heat 1");
        assertEquals(0, store.get(31L, HeatLevel.class).value(), "chain D: entity 31 → heat 0");
    }

    private static ComponentStore buildFourChainStore() {
        ComponentStore store = new ComponentStore();
        for (long id : new long[]{1L, 2L, 10L, 11L, 20L, 21L, 30L, 31L}) {
            store.spawn(id, new BlockPos((int) id, 0, 0), new HeatLevel(0));
        }
        return store;
    }

    private static long runFourChainScenario(
            int cores,
            BlockUpdatePartitioner partitioner,
            List<HeatWaveMsg> triggers) {
        ComponentStore store = buildFourChainStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setParallelism(cores);
            scheduler.setBlockUpdatePartitioner(partitioner);
            registerCascadeSystems(scheduler, triggers, 31L);
            scheduler.tick();
            return WorldStateHasher.hash(store, HeatLevel.class);
        }
    }
}
