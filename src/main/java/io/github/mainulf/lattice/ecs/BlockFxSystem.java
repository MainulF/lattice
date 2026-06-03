package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.List;

/**
 * Processes block-position update sources in deterministic position-sorted order (§2.5).
 *
 * <p>No {@code ACCESS} field → opaque by convention. Runs serial on the calling thread.
 * Global position-sort requires seeing all update sources simultaneously; entity-range
 * parallelism over a chunk cannot establish a global ordering, so BLOCK_FX stays serial
 * (the §2.5 redstone-wall aligns here: within one coupled update network it stays serial).
 *
 * <p>Firing rule: for each entity carrying {@link BlockPos}, sorted by position ascending
 * ({@link BlockPos#compareTo} — x then y then z), write {@link HeatLevel}{@code (pos.x())}
 * to every entity that already carries {@link HeatLevel}. Because all writes go through the
 * same {@link CommitBuffer} in insertion order, the stable sort in {@code applyCommits}
 * preserves firing order — the last-registered write wins, which is the highest-x source.
 */
@SystemDef(phase = Phase.BLOCK_FX, priority = 10)
public final class BlockFxSystem implements LatticeSystem {

    @Override
    public void run(View view, Commit commit) {
        long[] rawSources = view.query(BlockPos.class);
        if (rawSources.length == 0) return;

        // Sort source entity IDs by their BlockPos for deterministic firing order (§2.5)
        List<Long> sources = new ArrayList<>(rawSources.length);
        for (long id : rawSources) sources.add(id);
        sources.sort((a, b) -> view.get(a, BlockPos.class).compareTo(view.get(b, BlockPos.class)));

        long[] targets = view.query(HeatLevel.class);
        if (targets.length == 0) return;

        for (long srcId : sources) {
            BlockPos pos = view.get(srcId, BlockPos.class);
            for (long tgt : targets) {
                commit.set(tgt, new HeatLevel(pos.x()));
            }
        }
    }
}
