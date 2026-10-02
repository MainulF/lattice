package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** §1.6 chunk ownership: one total, replayable authority over chunk → region. */
class ChunkOwnershipTest {

    /** The pre-ownership {@code LatticeServer.regionForChunk}, verbatim. */
    private static int legacy(int cx, int cz, int n) {
        long key   = ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
        long mixed = (key ^ (key >>> 33)) * 0xFF51AFD7ED558CCDL;
        return (int) Long.remainderUnsigned(mixed >>> 1, n);
    }

    @Test
    void emptyLog_isExactlyTheStaticHash() {
        for (int n = 1; n <= 4; n++) {
            ChunkOwnership o = new ChunkOwnership(n);
            for (int x = -20; x <= 20; x++) for (int z = -20; z <= 20; z++) {
                assertEquals(legacy(x, z, n), o.owner(x, z), "n=" + n + " (" + x + "," + z + ")");
            }
            assertEquals(legacy(1_000_000, -3_000_000, n), o.owner(1_000_000, -3_000_000));
        }
    }

    @Test
    void merge_leavesNoChunkWithTheDissolvedRegion_andMovesNothingElse() {
        ChunkOwnership o = new ChunkOwnership(3);
        o.merge(1, 0);
        int moved = 0;
        for (int x = -30; x <= 30; x++) for (int z = -30; z <= 30; z++) {
            int before = legacy(x, z, 3), after = o.owner(x, z);
            assertNotEquals(1, after);
            if (before == 1) { assertEquals(0, after); moved++; } else assertEquals(before, after);
        }
        assertTrue(moved > 0);
    }

    @Test
    void split_movesExactlyTheSourceChunksAtOrAfterThePivot_forChunksNeverSeen() {
        ChunkOwnership o = new ChunkOwnership(2);
        o.merge(1, 0);                       // everything in region 0
        o.split(0, 1, ChunkOwnership.key(0, 1));
        for (int x = -30; x <= 30; x++) for (int z = -30; z <= 30; z++) {
            boolean upper = x > 0 || (x == 0 && z >= 1);
            assertEquals(upper ? 1 : 0, o.owner(x, z), "(" + x + "," + z + ")");
        }
        assertEquals(2, o.ops());
    }

    @Test
    void pivot_isTheMedianInXzOrder_independentOfInputOrder() {
        List<Long> keys = new ArrayList<>();
        for (int[] c : new int[][] {{0, 0}, {0, 1}, {-1, 5}, {2, -3}, {0, 1}}) keys.add(ChunkOwnership.key(c[0], c[1]));
        long expected = ChunkOwnership.key(0, 1); // sorted distinct: (-1,5) (0,0) (0,1) (2,-3)
        Random rnd = new Random(42);
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(keys, rnd);
            assertEquals(expected, ChunkOwnership.pivot(keys));
        }
        assertThrows(IllegalArgumentException.class, () -> ChunkOwnership.pivot(List.of(ChunkOwnership.key(3, 3))));
    }

    @Test
    void badOps_throw() {
        ChunkOwnership o = new ChunkOwnership(2);
        assertThrows(IllegalArgumentException.class, () -> o.merge(1, 1));
        assertThrows(IllegalArgumentException.class, () -> o.merge(2, 0));
        assertThrows(IllegalArgumentException.class, () -> new ChunkOwnership(0));
    }
}
