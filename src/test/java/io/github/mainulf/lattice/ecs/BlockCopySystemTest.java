package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Discriminating unit test for {@link BlockCopySystem} (4b.0 method).
 *
 * <p>BlockCopySystem reads a source block's opaque state ID from {@link View#blocks()} and
 * stages {@link Commit#setBlock} to a target position at a configurable trigger tick. The
 * test drives this MC-free using a fake {@link BlockSource} that returns a distinct ID for
 * the source position; the host drains {@link PhaseScheduler#drainBlockWrites()} to verify
 * the write is staged at exactly the right tick in the right (pos, id) shape.
 */
class BlockCopySystemTest {

    /** Distinct opaque state ID that a real ICE block would have. Fake value for tests. */
    private static final int ICE_STATE_ID = 99;

    /** Flat block source: returns ICE_STATE_ID at the source position, 0 (air) everywhere else. */
    private static BlockSource fakeWorldWithIceAt(int srcX, int srcY, int srcZ) {
        return new BlockSource() {
            @Override public int   surfaceHeight(int x, int z)            { return 0; }
            @Override public float frictionBelow(int x, int y, int z)     { return 0.6f; }
            @Override public int   blockStateId(int bx, int by, int bz)   {
                return (bx == srcX && by == srcY && bz == srcZ) ? ICE_STATE_ID : 0;
            }
        };
    }

    /**
     * Negative case: before the trigger tick, no block write is staged.
     * Exercises ticks 1..(triggerTick-1) — drain must be empty each time.
     */
    @Test
    void blockCopySystem_noWriteBeforeTriggerTick() {
        int triggerTick = 5;
        BlockPos src = new BlockPos(1, 0, 1);
        BlockPos tgt = new BlockPos(3, 0, 3);

        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(fakeWorldWithIceAt(src.x(), src.y(), src.z()));
            scheduler.register("block-copy", new BlockCopySystem(src, tgt, triggerTick),
                BlockCopySystem.ACCESS, Phase.MOVEMENT, 10);

            for (int t = 1; t < triggerTick; t++) {
                scheduler.tick();
                List<BlockWrite> writes = scheduler.drainBlockWrites();
                assertTrue(writes.isEmpty(),
                    "expected no block writes before trigger tick, but got " + writes.size() + " at tick " + t);
            }
        }
    }

    /**
     * Positive case: at the trigger tick exactly one {@link BlockWrite} is drained with
     * the correct target position and the state ID read from the source position.
     */
    @Test
    void blockCopySystem_exactlyOneWriteAtTriggerTick() {
        int triggerTick = 5;
        BlockPos src = new BlockPos(1, 0, 1);
        BlockPos tgt = new BlockPos(3, 0, 3);

        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(fakeWorldWithIceAt(src.x(), src.y(), src.z()));
            scheduler.register("block-copy", new BlockCopySystem(src, tgt, triggerTick),
                BlockCopySystem.ACCESS, Phase.MOVEMENT, 10);

            // Run up to (but not including) trigger tick, discarding writes
            for (int t = 1; t < triggerTick; t++) {
                scheduler.tick();
                scheduler.drainBlockWrites(); // discard
            }

            // At trigger tick: exactly one write
            scheduler.tick();
            List<BlockWrite> writes = scheduler.drainBlockWrites();
            assertEquals(1, writes.size(),
                "expected exactly 1 block write at trigger tick " + triggerTick);

            BlockWrite w = writes.get(0);
            assertEquals(tgt, w.pos(),
                "write must target the configured target position");
            assertEquals(ICE_STATE_ID, w.blockStateId(),
                "write must carry the opaque state ID read from the source position");
        }
    }

    /**
     * After the trigger tick, no further writes are staged (fire-once behaviour).
     */
    @Test
    void blockCopySystem_noWriteAfterTriggerTick() {
        int triggerTick = 3;
        BlockPos src = new BlockPos(2, 1, 2);
        BlockPos tgt = new BlockPos(5, 1, 5);

        ComponentStore store = new ComponentStore();
        store.spawn(1L, new Position(0.0, 0.0, 0.0), new Velocity(0.0, 0.0, 0.0));

        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.setBlockSource(fakeWorldWithIceAt(src.x(), src.y(), src.z()));
            scheduler.register("block-copy", new BlockCopySystem(src, tgt, triggerTick),
                BlockCopySystem.ACCESS, Phase.MOVEMENT, 10);

            // Run through and past trigger tick
            for (int t = 1; t <= triggerTick + 3; t++) {
                scheduler.tick();
                List<BlockWrite> writes = scheduler.drainBlockWrites();
                if (t < triggerTick) {
                    assertTrue(writes.isEmpty(), "no write before trigger at tick " + t);
                } else if (t == triggerTick) {
                    assertEquals(1, writes.size(), "exactly one write at trigger tick");
                } else {
                    assertTrue(writes.isEmpty(), "no write after trigger at tick " + t);
                }
            }
        }
    }

    /**
     * ACCESS is the opaque sentinel — BlockCopySystem fires once per tick via the serial
     * opaque path, never chunked, so its instance tick counter is single-threaded correct.
     * Opaque systems may coexist freely with declared systems in any phase (§3.4).
     */
    @Test
    void blockCopySystem_accessIsOpaque() {
        assertTrue(BlockCopySystem.ACCESS.isOpaque(),
            "BlockCopySystem must use OPAQUE access so the scheduler runs it exactly once per tick");
    }

    @Test
    void blockCopySystem_accessFieldFoundByReflection() throws Exception {
        java.lang.reflect.Field f = BlockCopySystem.class.getField("ACCESS");
        Access access = (Access) f.get(null);
        assertTrue(access.isOpaque(), "Reflection-path ACCESS must be opaque");
    }
}
