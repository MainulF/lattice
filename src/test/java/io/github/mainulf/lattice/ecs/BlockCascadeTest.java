package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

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
}
