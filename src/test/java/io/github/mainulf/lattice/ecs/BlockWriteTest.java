package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle for the §2.1 block-write path ({@link Commit#setBlock} → {@link PhaseScheduler#drainBlockWrites}).
 *
 * <p>Block writes are staged thread-locally during compute, accumulated for the whole tick, and
 * handed to the host (here, the test) in a deterministic apply order so the host can translate
 * the opaque {@code blockStateId} to a real block and write it to the {@code Level}. These tests
 * exercise the kernel half MC-free; {@code LatticeServer.applyBlockWrites} is the MC-aware half,
 * covered by {@code replayDiff} once a block-writing carve exists.
 */
class BlockWriteTest {

    /**
     * Fail-first: a system that calls {@code commit.setBlock} stages a write that the host drains.
     * Before this path existed, {@code drainBlockWrites} did not exist and the write had nowhere to
     * go — the staged op would be silently dropped at phase end.
     */
    @Test
    void stagedSetBlock_isDrainedToHost() {
        ComponentStore store = new ComponentStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("placer", (view, commit) ->
                commit.setBlock(new BlockPos(3, 4, 5), 42),
                Access.builder().build(), Phase.MOVEMENT, 0);
            scheduler.tick();

            List<BlockWrite> writes = scheduler.drainBlockWrites();
            assertEquals(1, writes.size(), "exactly one block write staged");
            assertEquals(new BlockPos(3, 4, 5), writes.get(0).pos());
            assertEquals(42, writes.get(0).blockStateId());
        }
    }

    /** Draining is destructive: a second drain in the same inter-tick window is empty. */
    @Test
    void drainBlockWrites_clearsBuffer() {
        ComponentStore store = new ComponentStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("placer", (view, commit) ->
                commit.setBlock(new BlockPos(0, 0, 0), 7),
                Access.builder().build(), Phase.MOVEMENT, 0);
            scheduler.tick();

            assertEquals(1, scheduler.drainBlockWrites().size());
            assertTrue(scheduler.drainBlockWrites().isEmpty(), "second drain is empty");
        }
    }

    /** No setBlock call → nothing to drain (the discriminating negative case). */
    @Test
    void noSetBlock_drainsEmpty() {
        ComponentStore store = new ComponentStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("noop", (view, commit) -> { },
                Access.builder().build(), Phase.MOVEMENT, 0);
            scheduler.tick();
            assertTrue(scheduler.drainBlockWrites().isEmpty());
        }
    }

    /**
     * Determinism: two systems write the same position; the drained list is ordered by
     * {@code (priority, systemId, pos)} so the higher-priority system's write applies last and
     * wins per position — independent of registration or execution order. The load-bearing
     * guarantee that block writes are core-count-and-schedule-invariant (§1.2).
     */
    @Test
    void blockWrites_areDeterministicallyOrdered_byPriority() {
        ComponentStore store = new ComponentStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            // Registered low-priority first, high-priority second — but priority, not order, decides.
            scheduler.register("low",  (view, commit) ->
                commit.setBlock(new BlockPos(1, 2, 3), 100),
                Access.builder().build(), Phase.MOVEMENT, 0);
            scheduler.register("high", (view, commit) ->
                commit.setBlock(new BlockPos(1, 2, 3), 200),
                Access.builder().build(), Phase.MOVEMENT, 100);
            scheduler.tick();

            List<BlockWrite> writes = scheduler.drainBlockWrites();
            assertEquals(2, writes.size());
            // Sorted ascending by priority: low (0) first, high (100) last → host applies last-wins.
            assertEquals(100, writes.get(0).blockStateId(), "priority-0 write applied first");
            assertEquals(200, writes.get(1).blockStateId(), "priority-100 write applied last (wins)");
        }
    }

    /**
     * Within one system, two writes to the same position are kept in call order (stable sort),
     * so the host applies the later call last — last-call-wins at equal (priority, systemId, pos).
     */
    @Test
    void sameSystemSamePosition_lastCallAppliesLast() {
        ComponentStore store = new ComponentStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("placer", (view, commit) -> {
                commit.setBlock(new BlockPos(2, 2, 2), 11);
                commit.setBlock(new BlockPos(2, 2, 2), 22);
            }, Access.builder().build(), Phase.MOVEMENT, 0);
            scheduler.tick();

            List<BlockWrite> writes = scheduler.drainBlockWrites();
            assertEquals(2, writes.size());
            assertEquals(22, writes.get(writes.size() - 1).blockStateId(), "last call applies last");
        }
    }

    /**
     * Block writes from multiple phases in one tick all accumulate and drain together,
     * still sorted into one deterministic order across phases.
     */
    @Test
    void blockWrites_accumulateAcrossPhases() {
        ComponentStore store = new ComponentStore();
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            scheduler.register("input-placer", (view, commit) ->
                commit.setBlock(new BlockPos(0, 0, 0), 1),
                Access.builder().build(), Phase.INPUT, 0);
            scheduler.register("ai-placer", (view, commit) ->
                commit.setBlock(new BlockPos(9, 9, 9), 2),
                Access.builder().build(), Phase.AI, 0);
            scheduler.tick();

            List<BlockWrite> writes = scheduler.drainBlockWrites();
            assertEquals(2, writes.size(), "writes from both phases drained together");
        }
    }
}
