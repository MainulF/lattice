package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for {@link BlockSource#blockStateId} (4b.0 method).
 *
 * <p>Discriminating scenario: two entities sit on different block types.
 * A stub {@link BlockSource} returns ID=1 for x &le; 5 (simulating ice) and
 * ID=2 for x &gt; 5 (simulating grass). A system echoes the ID into a
 * {@link HeatLevel} component so it can be asserted. With {@link BlockSource#NONE}
 * both entities would receive ID 0 — the two assertions about distinct IDs would
 * fail for exactly that behavioral reason, confirming the oracle discriminates.
 */
class BlockStateIdTest {

    /** Stub: two-block-type world keyed on blockX. */
    private static BlockSource twoTypeWorld() {
        return new BlockSource() {
            @Override public int   surfaceHeight(int x, int z)        { return 0; }
            @Override public float frictionBelow(int x, int y, int z) { return 0.6f; }
            @Override public int   blockStateId(int x, int y, int z)  { return x <= 5 ? 1 : 2; }
        };
    }

    private static ComponentStore buildStore() {
        ComponentStore store = new ComponentStore();
        // entity 1 at x=3 (type A, id=1), entity 2 at x=9 (type B, id=2)
        store.spawn(1L, new BlockPos(3, 0, 0), new HeatLevel(0));
        store.spawn(2L, new BlockPos(9, 0, 0), new HeatLevel(0));
        return store;
    }

    /**
     * Golden-value oracle: system reads blockStateId per entity and echoes it into HeatLevel.
     * Entity 1 (x=3) → id=1; entity 2 (x=9) → id=2.
     *
     * <p>Fail-first: with BlockSource.NONE (blockStateId always 0) both entities get
     * HeatLevel(0), causing both assertEquals to fail for exactly the behavioral reason
     * that NONE cannot distinguish block types.
     */
    @Test
    void blockStateId_discriminatesTwoBlockTypes() {
        ComponentStore store = buildStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(twoTypeWorld());
            Access access = Access.builder().reads(BlockPos.class).writes(HeatLevel.class).build();
            scheduler.register("echo_block_id", (view, commit) -> {
                for (long id : view.query(BlockPos.class)) {
                    BlockPos pos = view.get(id, BlockPos.class);
                    int stateId = view.blocks().blockStateId(pos.x(), pos.y(), pos.z());
                    commit.set(id, new HeatLevel(stateId));
                }
            }, access, Phase.MOVEMENT, 0);
            scheduler.tick();
        }
        assertEquals(1, store.get(1L, HeatLevel.class).value(),
            "entity at x=3 must receive blockStateId 1 (type A / ice)");
        assertEquals(2, store.get(2L, HeatLevel.class).value(),
            "entity at x=9 must receive blockStateId 2 (type B / grass)");
    }

    /** Documents the fail-first property: NONE returns 0 for every position. */
    @Test
    void blockSource_NONE_blockStateId_isZero() {
        assertEquals(0, BlockSource.NONE.blockStateId(3, 64, 3),
            "NONE.blockStateId must return 0 (air) everywhere");
        assertEquals(0, BlockSource.NONE.blockStateId(9, 64, 9),
            "NONE.blockStateId must return 0 (air) everywhere — no block-type discrimination");
    }

    /** Determinism oracle: blockStateId read path is hash-flat at 1, 2, and 4 scheduler cores. */
    @Test
    void blockStateId_hashFlatAcrossCoreCounts() {
        DeterminismHarness.Scenario scenario = new DeterminismHarness.Scenario() {
            @Override
            public ComponentStore buildStore() { return BlockStateIdTest.buildStore(); }

            @Override
            public void registerSystems(PhaseScheduler scheduler) {
                scheduler.setBlockSource(twoTypeWorld());
                Access access = Access.builder().reads(BlockPos.class).writes(HeatLevel.class).build();
                scheduler.register("echo_block_id", (view, commit) -> {
                    for (long id : view.query(BlockPos.class)) {
                        BlockPos pos = view.get(id, BlockPos.class);
                        commit.set(id, new HeatLevel(view.blocks().blockStateId(pos.x(), pos.y(), pos.z())));
                    }
                }, access, Phase.MOVEMENT, 0);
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
}
