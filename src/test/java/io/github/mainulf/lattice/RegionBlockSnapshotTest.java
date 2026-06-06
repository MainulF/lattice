package io.github.mainulf.lattice;

import net.minecraft.SharedConstants;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MC-bootstrap integration test for {@link RegionBlockSnapshot#blockStateId} (§2.1).
 *
 * <p>The stub tests in {@link io.github.mainulf.lattice.ecs.BlockStateIdTest} cover the
 * ECS-layer contract; this class tests the live {@code Block.getId(BlockState)} path
 * with real MC registries.
 *
 * <p>Two discriminating properties (4b.0):
 * <ol>
 *   <li>Two distinct states of the same block type yield different ids — proves
 *       full-state granularity (not just block-type discrimination).
 *       A block-only registry lookup would return identical ids for both states.</li>
 *   <li>Uncaptured position returns {@code Block.getId(AIR)} — same as live Level,
 *       confirming the uncaptured-section air contract (§2.1).</li>
 * </ol>
 *
 * <p>Sections are injected via reflection to avoid needing a real {@link net.minecraft.world.level.Level}
 * for {@link RegionBlockSnapshot#capture}. {@link LevelChunkSection#getBlockState} and
 * {@link LevelChunkSection#setBlockState} do not access biomes, so biomes may be null.
 */
class RegionBlockSnapshotTest {

    @BeforeAll
    static void bootstrapMc() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * Build a {@link RegionBlockSnapshot} with section (cx=0,sy=0,cz=0) populated with
     * {@code stateA} at local (0,0,0) and {@code stateB} at local (1,0,0). Biomes are null —
     * safe because {@code getBlockState}/{@code setBlockState} never access the biome palette.
     */
    private static RegionBlockSnapshot snapshotWith(BlockState stateA, BlockState stateB)
            throws Exception {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState> container =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        LevelChunkSection section = new LevelChunkSection(container, null);
        section.setBlockState(0, 0, 0, stateA, false);
        section.setBlockState(1, 0, 0, stateB, false);

        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();
        Field sectionsField = RegionBlockSnapshot.class.getDeclaredField("sections");
        sectionsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<Long, LevelChunkSection> sections =
                (Map<Long, LevelChunkSection>) sectionsField.get(snapshot);
        sections.put(SectionPos.asLong(0, 0, 0), section);
        return snapshot;
    }

    /**
     * Two distinct states of OAK_LOG (axis=X vs axis=Z) must produce different blockStateIds,
     * and each must equal {@code Block.getId(thatState)}.
     *
     * <p>This is the load-bearing assertion: it fails for any implementation that delegates
     * to a block-id registry (which returns the same id for all states of one block), and
     * passes only when {@code Block.getId(BlockState)} is used (full state granularity).
     */
    @Test
    void blockStateId_distinguishesTwoStatesOfSameBlock() throws Exception {
        List<BlockState> states = Blocks.OAK_LOG.getStateDefinition().getPossibleStates();
        assertTrue(states.size() >= 2, "OAK_LOG must have at least two states (axis variants)");
        BlockState stateA = states.get(0);
        BlockState stateB = states.get(states.size() - 1);
        // Precondition: the two chosen states must genuinely differ in Block.BLOCK_STATE_REGISTRY.
        assertNotEquals(Block.getId(stateA), Block.getId(stateB),
                "test precondition: chosen OAK_LOG states must have distinct registry ids");

        RegionBlockSnapshot snapshot = snapshotWith(stateA, stateB);

        int idA = snapshot.blockStateId(0, 0, 0);
        int idB = snapshot.blockStateId(1, 0, 0);

        assertEquals(Block.getId(stateA), idA,
                "blockStateId at world (0,0,0) must match Block.getId(stateA)");
        assertEquals(Block.getId(stateB), idB,
                "blockStateId at world (1,0,0) must match Block.getId(stateB)");
        assertNotEquals(idA, idB,
                "two different states of the same block must produce distinct ids — " +
                "fails for a block-only registry but passes for Block.getId(BlockState)");
    }

    /**
     * Uncaptured position (section not in the snapshot) returns air's id, matching a live
     * Level.getBlockState call which also returns AIR for unloaded/unset positions.
     */
    @Test
    void blockStateId_uncapturedSection_returnsAirId() {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();
        int airId = Block.getId(Blocks.AIR.defaultBlockState());
        assertEquals(airId, snapshot.blockStateId(0, 0, 0),
                "uncaptured position must return air's blockStateId (§2.1 air-for-uncaptured contract)");
    }
}
