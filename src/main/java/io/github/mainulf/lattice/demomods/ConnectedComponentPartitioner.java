package io.github.mainulf.lattice.demomods;

import io.github.mainulf.lattice.ecs.BlockPos;
import io.github.mainulf.lattice.ecs.BlockUpdateEntry;
import io.github.mainulf.lattice.ecs.BlockUpdatePartitioner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.BiPredicate;

/**
 * Graph-topology block-update partitioner (Layer 3 reference mod, §2.5).
 *
 * <p>Detects independent sub-networks in a position-sorted batch using Union-Find with an
 * adjacency predicate supplied by the mod. Each connected component becomes its own partition,
 * allowing the engine to execute disjoint components in parallel.
 *
 * <p>Correctness contract: the adjacency predicate must be symmetric and must reflect real
 * cascade edges. A predicate that severs real edges produces incorrect results without
 * detection — that contract belongs to the mod, not the engine (§2.5).
 *
 * <p>Complexity: O(n²) adjacency checks per batch — suitable for small cascade batches.
 */
public final class ConnectedComponentPartitioner implements BlockUpdatePartitioner {

    private final BiPredicate<BlockPos, BlockPos> adjacent;

    public ConnectedComponentPartitioner(BiPredicate<BlockPos, BlockPos> adjacent) {
        this.adjacent = adjacent;
    }

    @Override
    public List<List<BlockUpdateEntry>> partition(List<BlockUpdateEntry> updates) {
        int n = updates.size();
        if (n == 0) return List.of();

        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;

        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (adjacent.test(updates.get(i).pos(), updates.get(j).pos())) {
                    union(parent, i, j);
                }
            }
        }

        LinkedHashMap<Integer, List<BlockUpdateEntry>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(updates.get(i));
        }

        return new ArrayList<>(groups.values());
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]; // path halving
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a);
        int rb = find(parent, b);
        if (ra != rb) parent[rb] = ra;
    }
}
