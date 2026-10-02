package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The single authority over which region owns a chunk (§1.6). A total function over every chunk
 * coordinate — loaded or not, now or later — so a chunk that loads after a topology change still
 * has exactly one owner.
 *
 * <p>Ownership is a static hash stripe (the base partition) followed by an ordered log of pure
 * topology ops. {@link #owner} replays the log; with an empty log it is exactly the hash, so a
 * run with no split/merge is unaffected by construction. Ops move <em>chunks</em>, never
 * individual entities: an entity's region is always the owner of the chunk it stands in.
 *
 * <p>Single-owner (§2): mutated only by the split/merge policy on the GlobalTickThread, between
 * region ticks.
 */
public final class ChunkOwnership {

    private sealed interface Op permits Merge, Split {}

    /** Every chunk owned by {@code from} moves to {@code to}. */
    private record Merge(int from, int to) implements Op {}

    /** Chunks owned by {@code from} at or after the pivot, in (x, z) order, move to {@code to}. */
    private record Split(int from, int to, int pivotX, int pivotZ) implements Op {}

    private final int numRegions;
    private final List<Op> log = new ArrayList<>();

    public ChunkOwnership(int numRegions) {
        if (numRegions < 1) throw new IllegalArgumentException("numRegions must be >= 1: " + numRegions);
        this.numRegions = numRegions;
    }

    /** The base partition: a fibonacci-style hash stripe over the packed chunk key. */
    public static int hashOwner(int chunkX, int chunkZ, int numRegions) {
        long key   = ((long) chunkX << 32) ^ (chunkZ & 0xFFFFFFFFL);
        long mixed = (key ^ (key >>> 33)) * 0xFF51AFD7ED558CCDL;
        return (int) Long.remainderUnsigned(mixed >>> 1, numRegions);
    }

    public int owner(int chunkX, int chunkZ) {
        int r = hashOwner(chunkX, chunkZ, numRegions);
        for (Op op : log) {
            switch (op) {
                case Merge m -> { if (r == m.from()) r = m.to(); }
                case Split s -> {
                    if (r == s.from() && compare(chunkX, chunkZ, s.pivotX(), s.pivotZ()) >= 0) r = s.to();
                }
            }
        }
        return r;
    }

    /** Region {@code from} dissolves into {@code to}: afterwards no chunk is owned by {@code from}. */
    public void merge(int from, int to) {
        check(from, to);
        log.add(new Merge(from, to));
    }

    /** Move {@code from}'s chunks at or after {@code pivot} (see {@link #pivot}) to {@code to}. */
    public void split(int from, int to, long pivot) {
        check(from, to);
        log.add(new Split(from, to, chunkX(pivot), chunkZ(pivot)));
    }

    /** Number of topology ops applied so far. */
    public int ops() { return log.size(); }

    /**
     * The split point for a region occupying {@code chunkKeys}: the median chunk in (x, z) order,
     * so the region's occupied chunks divide into two non-empty halves. A pure function of the
     * set — independent of iteration order. Throws if fewer than two distinct chunks: a region
     * standing in one chunk cannot split spatially (chunk ownership is never divided).
     */
    public static long pivot(Collection<Long> chunkKeys) {
        long[] keys = chunkKeys.stream().mapToLong(Long::longValue).distinct()
            .boxed().sorted((a, b) -> compare(chunkX(a), chunkZ(a), chunkX(b), chunkZ(b)))
            .mapToLong(Long::longValue).toArray();
        if (keys.length < 2) {
            throw new IllegalArgumentException("A region in " + keys.length + " chunk(s) cannot split");
        }
        return keys[keys.length / 2];
    }

    public static long key(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    public static int chunkX(long key) { return (int) (key >> 32); }

    public static int chunkZ(long key) { return (int) key; }

    private static int compare(int ax, int az, int bx, int bz) {
        int c = Integer.compare(ax, bx);
        return c != 0 ? c : Integer.compare(az, bz);
    }

    private void check(int from, int to) {
        if (from == to || from < 0 || to < 0 || from >= numRegions || to >= numRegions) {
            throw new IllegalArgumentException("Bad ownership op " + from + " -> " + to
                + " (numRegions=" + numRegions + ")");
        }
    }
}
