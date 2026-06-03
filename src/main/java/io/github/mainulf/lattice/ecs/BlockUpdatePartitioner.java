package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.List;

/**
 * Partitions a sorted batch of pending block updates into independent sub-networks for
 * the BLOCK_FX cascade (§2.5).
 *
 * <p>Each returned list is an independent partition: when the scheduler has a thread pool
 * available and there is more than one partition, they execute concurrently. The engine
 * cannot verify disjointness — that contract belongs to the mod. A lying partitioner that
 * severs a real cascade edge between networks produces incorrect results without detection.
 *
 * <p>{@link #IDENTITY} is always correct: it places all updates in one serial partition.
 * Use it when the network decomposition is unknown or not worth declaring.
 */
public interface BlockUpdatePartitioner {

    /**
     * Partition a position-sorted batch of block updates.
     *
     * @param updates  position-sorted list of pending updates; never null, may be empty
     * @return         one or more non-empty partitions; the engine skips empty outer lists
     *                 returned here so a partitioner may return empty sub-lists safely
     */
    List<List<BlockUpdateEntry>> partition(List<BlockUpdateEntry> updates);

    /** Single-partition (serial, always correct) identity partitioner. */
    BlockUpdatePartitioner IDENTITY = updates -> {
        if (updates.isEmpty()) return List.of();
        List<BlockUpdateEntry> copy = new ArrayList<>(updates);
        return List.of(copy);
    };
}
