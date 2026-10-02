package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * §2.5 sub-track D (fluids): resolves one drain of Lattice-owned water scheduled ticks from
 * engine-owned block storage, MC-free.
 *
 * <p><b>Shape of the computation (§2.5).</b> {@link #drainDue} collects every due entry across
 * all region queues and sorts it into vanilla's own drain order — a total order on the entries
 * themselves, never on which queue (region) held them, so the result is invariant under any
 * region partition (§1.6). {@link #resolve} then groups the due entries into connected
 * components (entries close enough that one's writes can reach the other's reads) and simulates
 * each component serially, in entry order, against a private overlay of the snapshot: a serial
 * fixpoint per connected network, with distinct networks independent of each other (and so of
 * the order — or thread — they are resolved in).
 *
 * <p><b>Exactness.</b> The per-tick simulation is a line-for-line port of vanilla's
 * {@code FlowingFluid.tick} (getNewLiquid, spread, spreadToSides, getSpread, getSlopeDistance,
 * isWaterHole, canPassThroughWall, ...) restricted to the states {@link FluidProps#modelled}
 * accepts: air, water's own {@code LiquidBlock}, and full-cube blocks whose class reacts to no
 * neighbour update. A component that reads anything else — or an uncaptured position — is not
 * guessed at: every one of its entries becomes a {@link FluidOp#VANILLA_TICK} and vanilla runs
 * it. Every modelled tick also carries its <em>read set</em>: each position it read and the
 * state it assumed there at the start of the tick. The host checks the read set against the
 * live level before applying the tick's ops and falls back to vanilla for the rest of the
 * component on any mismatch (optimistic compute, validated commit), so a stale snapshot or an
 * unmodelled side effect from another component can cost speed but never correctness.
 *
 * <p><b>Interaction bound.</b> One water tick at {@code p} reads within horizontal Manhattan
 * distance 5 of {@code p} (getSlopeDistance's 4 passes plus the isHole read) at
 * {@code dy ∈ [-2, +1]}, and writes within Manhattan 1 at {@code dy ∈ [-1, 0]}. Two ticks can
 * therefore only influence each other within horizontal Manhattan 6 and {@code |dy| ≤ 2};
 * components join entries within Chebyshev 6 horizontally and {@code |dy| ≤ 3}, a superset.
 */
public final class FluidTickResolver {

    /** Vanilla's per-drain cap ({@code ServerLevel.tick}: {@code fluidTicks.tick(tick, 65536, ...)}). */
    public static final int MAX_TICKS = 65536;

    // Direction 3D data values (== ordinal) and steps, vanilla Direction order.
    static final int DOWN = 0, UP = 1, NORTH = 2, SOUTH = 3, WEST = 4, EAST = 5;
    private static final int[] STEP_X = { 0, 0, 0, 0, -1, 1 };
    private static final int[] STEP_Y = { -1, 1, 0, 0, 0, 0 };
    private static final int[] STEP_Z = { 0, 0, -1, 1, 0, 0 };
    private static final int[] OPPOSITE = { UP, DOWN, SOUTH, NORTH, EAST, WEST };
    /** {@code Direction.Plane.HORIZONTAL} iteration order. */
    private static final int[] HORIZONTAL = { NORTH, EAST, SOUTH, WEST };
    /** {@code EnumMap<Direction, _>} iteration order restricted to horizontals (ordinal order). */
    private static final int[] HORIZONTAL_BY_ORDINAL = { NORTH, SOUTH, WEST, EAST };

    private static final int REACH_XZ = 6;
    private static final int REACH_Y = 3;

    /** Vanilla's {@code ScheduledTick.DRAIN_ORDER}: trigger tick, then priority, then sub-tick order. */
    public static final Comparator<PendingFluidTick> DRAIN_ORDER = Comparator
        .comparingLong(PendingFluidTick::triggerTick)
        .thenComparingInt(PendingFluidTick::priority)
        .thenComparingLong(PendingFluidTick::seq);

    /** Chunk-level ticking predicate — vanilla's {@code LevelTicks} {@code tickCheck}. */
    @FunctionalInterface
    public interface ChunkTickable {
        boolean test(int chunkX, int chunkZ);
    }

    /**
     * One resolved due tick.
     *
     * @param component index of its connected component (dense, in first-entry order)
     * @param modelled  false: {@code ops} is a single {@link FluidOp#VANILLA_TICK}
     * @param reads     the read set, as {@code (x, y, z, stateId)} quadruples: every position
     *                  the tick read whose state it did not itself write first, with the state
     *                  assumed there at the start of the tick. Empty when not modelled.
     * @param ops       effects, in vanilla call order
     */
    public record ResolvedTick(PendingFluidTick entry, int component, boolean modelled,
                               int[] reads, List<FluidOp> ops) {}

    /**
     * @param ticks      every due entry, in drain order
     * @param components number of connected components
     * @param firstBail  why the first unmodelled component was handed back to vanilla, or null
     */
    public record Result(List<ResolvedTick> ticks, int components, String firstBail) {
        public int modelledCount() {
            int n = 0;
            for (ResolvedTick t : ticks) if (t.modelled()) n++;
            return n;
        }

        public int fallbackCount() { return ticks.size() - modelledCount(); }
    }

    private FluidTickResolver() {}

    /**
     * Remove and return every due entry — {@code triggerTick <= gameTime} in a ticking chunk —
     * from all {@code queues}, in {@link #DRAIN_ORDER}, at most {@code maxTicks} of them (the
     * rest stay queued, as in vanilla). Mirrors {@code LevelTicks.collectTicks}: every due tick
     * is collected before any runs, so a tick scheduled while the drain runs (water's delay is
     * at least 1) is never part of it.
     */
    public static List<PendingFluidTick> drainDue(List<PendingFluidTick>[] queues, long gameTime,
                                                  ChunkTickable tickable, int maxTicks) {
        List<PendingFluidTick> due = new ArrayList<>();
        for (List<PendingFluidTick> q : queues) {
            for (PendingFluidTick p : q) {
                if (p.triggerTick() <= gameTime
                        && tickable.test(Math.floorDiv(p.x(), 16), Math.floorDiv(p.z(), 16))) {
                    due.add(p);
                }
            }
        }
        if (due.isEmpty()) return due;
        due.sort(DRAIN_ORDER);
        if (due.size() > maxTicks) due = new ArrayList<>(due.subList(0, maxTicks));
        Set<PendingFluidTick> taken = Collections.newSetFromMap(new IdentityHashMap<>());
        taken.addAll(due);
        for (List<PendingFluidTick> q : queues) q.removeIf(taken::contains);
        return due;
    }

    /**
     * Resolve {@code due} (already in drain order, from {@link #drainDue}).
     *
     * @param canConvertToSource    the {@code WATER_SOURCE_CONVERSION} game rule, read once —
     *                              a game rule cannot change during a fluid drain
     * @param forceFallback         hand every component to vanilla (host-plumbing check)
     * @param reverseComponentOrder simulate components last-first; must not change the result
     */
    public static Result resolve(List<PendingFluidTick> due, FluidBlockView view, FluidProps props,
                                 boolean canConvertToSource, boolean forceFallback,
                                 boolean reverseComponentOrder) {
        int n = due.size();
        int[] component = components(due);
        int numComponents = 0;
        for (int c : component) numComponents = Math.max(numComponents, c + 1);
        List<List<Integer>> members = new ArrayList<>(numComponents);
        for (int c = 0; c < numComponents; c++) members.add(new ArrayList<>());
        for (int i = 0; i < n; i++) members.get(component[i]).add(i);

        ResolvedTick[] out = new ResolvedTick[n];
        String firstBail = null;
        int firstBailComponent = Integer.MAX_VALUE;
        for (int k = 0; k < numComponents; k++) {
            int c = reverseComponentOrder ? numComponents - 1 - k : k;
            String bail = forceFallback ? "forced" : null;
            if (bail == null) {
                Sim sim = new Sim(view, props, canConvertToSource);
                try {
                    for (int i : members.get(c)) out[i] = sim.tick(due.get(i), c);
                } catch (Bail b) {
                    bail = b.getMessage();
                }
            }
            if (bail != null) {
                for (int i : members.get(c)) {
                    PendingFluidTick e = due.get(i);
                    out[i] = new ResolvedTick(e, c, false, new int[0],
                        List.of(FluidOp.vanillaTick(e.x(), e.y(), e.z(), e.fluidTypeId())));
                }
                // Report the bail of the lowest-numbered component, whatever the visit order.
                if (c < firstBailComponent) {
                    firstBailComponent = c;
                    firstBail = bail;
                }
            }
        }
        return new Result(List.of(out), numComponents, firstBail);
    }

    // ── Components ───────────────────────────────────────────────────────────

    /**
     * Union-find over entries within {@link #REACH_XZ} (Chebyshev, horizontal) and
     * {@link #REACH_Y}; components numbered densely in order of their first entry.
     */
    static int[] components(List<PendingFluidTick> due) {
        int n = due.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        // Buckets one reach wide: any two entries within reach sit in adjacent buckets.
        Map<Long, List<Integer>> buckets = new HashMap<>();
        for (int i = 0; i < n; i++) {
            PendingFluidTick p = due.get(i);
            buckets.computeIfAbsent(bucketKey(Math.floorDiv(p.x(), REACH_XZ + 1),
                    Math.floorDiv(p.y(), REACH_Y + 1), Math.floorDiv(p.z(), REACH_XZ + 1)),
                k -> new ArrayList<>()).add(i);
        }
        for (int i = 0; i < n; i++) {
            PendingFluidTick p = due.get(i);
            int bx = Math.floorDiv(p.x(), REACH_XZ + 1);
            int by = Math.floorDiv(p.y(), REACH_Y + 1);
            int bz = Math.floorDiv(p.z(), REACH_XZ + 1);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                List<Integer> bucket = buckets.get(bucketKey(bx + dx, by + dy, bz + dz));
                if (bucket == null) continue;
                for (int j : bucket) {
                    if (j <= i) continue;
                    PendingFluidTick q = due.get(j);
                    if (Math.abs(p.x() - q.x()) <= REACH_XZ && Math.abs(p.z() - q.z()) <= REACH_XZ
                            && Math.abs(p.y() - q.y()) <= REACH_Y) {
                        union(parent, i, j);
                    }
                }
            }
        }
        int[] component = new int[n];
        Map<Integer, Integer> dense = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int root = find(parent, i);
            Integer c = dense.get(root);
            if (c == null) {
                c = dense.size();
                dense.put(root, c);
            }
            component[i] = c;
        }
        return component;
    }

    private static long bucketKey(int bx, int by, int bz) {
        return ((long) (bx & 0x1FFFFF) << 42) | ((long) (bz & 0x1FFFFF) << 21) | (by & 0x1FFFFF);
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra != rb) parent[Math.max(ra, rb)] = Math.min(ra, rb);
    }

    static long posKey(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    // ── Simulation ───────────────────────────────────────────────────────────

    /** Thrown on any read the model cannot decide exactly; aborts the whole component. */
    private static final class Bail extends RuntimeException {
        Bail(String reason) { super(reason, null, false, false); }
    }

    /** One component's serial simulation: an overlay of its own writes on the snapshot view. */
    private static final class Sim {
        private final FluidBlockView view;
        private final FluidProps props;
        private final boolean canConvertToSource;
        private final Map<Long, Integer> overlay = new HashMap<>();

        // Per-tick state.
        private final Set<Long> writtenThisTick = new HashSet<>();
        private final Set<Long> readThisTick = new HashSet<>();
        private int[] reads = new int[64];
        private int readLen;
        private List<FluidOp> ops;
        private int tickingType;

        Sim(FluidBlockView view, FluidProps props, boolean canConvertToSource) {
            this.view = view;
            this.props = props;
            this.canConvertToSource = canConvertToSource;
        }

        ResolvedTick tick(PendingFluidTick e, int component) {
            writtenThisTick.clear();
            readThisTick.clear();
            readLen = 0;
            ops = new ArrayList<>();
            tickingType = e.fluidTypeId();
            int x = e.x(), y = e.y(), z = e.z();

            // ServerLevel.tickFluid: only if the fluid at pos is still the scheduled type.
            int blockState = read(x, y, z);
            int fluid = props.fluidCode(blockState);
            if (fluid != FluidProps.EMPTY && props.fluidTypeId(fluid) == tickingType) {
                // FlowingFluid.tick
                if (!FluidProps.isSource(fluid)) {
                    int newFluid = newLiquid(x, y, z, read(x, y, z));
                    if (newFluid == FluidProps.EMPTY) {
                        fluid = newFluid;
                        blockState = props.legacyStateId(FluidProps.EMPTY);
                        write(x, y, z, blockState);
                        ops.add(FluidOp.set(x, y, z, blockState));
                    } else if (newFluid != fluid) {
                        fluid = newFluid;
                        blockState = props.legacyStateId(newFluid);
                        write(x, y, z, blockState);
                        ops.add(FluidOp.set(x, y, z, blockState));
                        ops.add(FluidOp.schedule(x, y, z, props.fluidTypeId(newFluid), props.tickDelay()));
                    }
                }
                spread(x, y, z, blockState, fluid);
            }
            return new ResolvedTick(e, component, true, Arrays.copyOf(reads, readLen), List.copyOf(ops));
        }

        private int read(int x, int y, int z) {
            long key = posKey(x, y, z);
            Integer o = overlay.get(key);
            int s = o != null ? o : view.stateAt(x, y, z);
            if (s == FluidBlockView.UNCAPTURED) throw new Bail("uncaptured " + x + "," + y + "," + z);
            if (!props.modelled(s)) throw new Bail("unmodelled state " + s + " at " + x + "," + y + "," + z);
            if (!writtenThisTick.contains(key) && readThisTick.add(key)) {
                if (readLen + 4 > reads.length) reads = Arrays.copyOf(reads, reads.length * 2);
                reads[readLen++] = x;
                reads[readLen++] = y;
                reads[readLen++] = z;
                reads[readLen++] = s;
            }
            return s;
        }

        private void write(int x, int y, int z, int stateId) {
            long key = posKey(x, y, z);
            overlay.put(key, stateId);
            writtenThisTick.add(key);
        }

        private boolean isWater(int code) { return code != FluidProps.EMPTY; }

        /** {@code canPassThroughWall} for modelled states (collision shape is block or empty). */
        private boolean canPassThroughWall(int sourceState, int targetState) {
            return !props.fullShape(targetState) && !props.fullShape(sourceState);
        }

        /** {@code canMaybePassThrough}. */
        private boolean canMaybePassThrough(int sourceState, int testState) {
            return !FluidProps.isSource(props.fluidCode(testState))
                && props.canHoldAnyFluid(testState)
                && canPassThroughWall(sourceState, testState);
        }

        /**
         * {@code FluidState.canBeReplacedWith}: empty fluid always; water only downwards by a
         * non-water fluid (which for water's own spread means only by empty).
         */
        private boolean canBeReplacedWith(int existing, int replacement, int direction) {
            if (existing == FluidProps.EMPTY) return true;
            return direction == DOWN && replacement == FluidProps.EMPTY;
        }

        /** {@code FlowingFluid.getNewLiquid}. */
        private int newLiquid(int x, int y, int z, int state) {
            int highestNeighbor = 0;
            int neighbourSources = 0;
            for (int d : HORIZONTAL) {
                int s = read(x + STEP_X[d], y, z + STEP_Z[d]);
                int f = props.fluidCode(s);
                if (isWater(f) && canPassThroughWall(state, s)) {
                    if (FluidProps.isSource(f)) neighbourSources++;
                    highestNeighbor = Math.max(highestNeighbor, FluidProps.amount(f));
                }
            }
            if (neighbourSources >= 2 && canConvertToSource) {
                int below = read(x, y - 1, z);
                if (props.solid(below) || FluidProps.isSource(props.fluidCode(below))) {
                    return FluidProps.SOURCE;
                }
            }
            int above = read(x, y + 1, z);
            if (isWater(props.fluidCode(above)) && canPassThroughWall(state, above)) {
                return FluidProps.flowing(8, true);
            }
            int amount = highestNeighbor - props.dropOff();
            return amount <= 0 ? FluidProps.EMPTY : FluidProps.flowing(amount, false);
        }

        /** {@code FlowingFluid.spread}. */
        private void spread(int x, int y, int z, int state, int fluid) {
            if (fluid == FluidProps.EMPTY) return;
            int belowState = read(x, y - 1, z);
            int belowFluid = props.fluidCode(belowState);
            if (canMaybePassThrough(state, belowState)) {
                int newBelow = newLiquid(x, y - 1, z, belowState);
                // canHoldSpecificFluid is always true: modelled states are never containers.
                if (canBeReplacedWith(belowFluid, newBelow, DOWN)) {
                    spreadTo(x, y - 1, z, DOWN, newBelow);
                    if (sourceNeighborCount(x, y, z) >= 3) spreadToSides(x, y, z, fluid, state);
                    return;
                }
            }
            if (FluidProps.isSource(fluid) || !isWaterHole(state, x, y - 1, z, belowState)) {
                spreadToSides(x, y, z, fluid, state);
            }
        }

        /** {@code FlowingFluid.spreadToSides}. */
        private void spreadToSides(int x, int y, int z, int fluid, int state) {
            int neighbor = FluidProps.amount(fluid) - props.dropOff();
            if (FluidProps.isFalling(fluid)) neighbor = 7;
            if (neighbor <= 0) return;
            int[] spreads = getSpread(x, y, z, state);
            for (int d : HORIZONTAL_BY_ORDINAL) {
                if (spreads[d] < 0) continue;
                int nx = x + STEP_X[d], nz = z + STEP_Z[d];
                read(nx, y, nz);  // spreadTo's own level.getBlockState(neighborPos)
                spreadTo(nx, y, nz, d, spreads[d]);
            }
        }

        /**
         * {@code FlowingFluid.spreadTo} for a modelled target (air or water — never a container,
         * never a block that must drop): the target becomes the fluid's legacy block.
         */
        private void spreadTo(int x, int y, int z, int direction, int target) {
            int legacy = props.legacyStateId(target);
            write(x, y, z, legacy);
            ops.add(FluidOp.spread(x, y, z, direction, legacy, tickingType));
        }

        /** {@code FlowingFluid.sourceNeighborCount}. */
        private int sourceNeighborCount(int x, int y, int z) {
            int count = 0;
            for (int d : HORIZONTAL) {
                if (FluidProps.isSource(props.fluidCode(read(x + STEP_X[d], y, z + STEP_Z[d])))) count++;
            }
            return count;
        }

        /** {@code FlowingFluid.isWaterHole}. */
        private boolean isWaterHole(int topState, int bx, int by, int bz, int bottomState) {
            if (!canPassThroughWall(topState, bottomState)) return false;
            if (isWater(props.fluidCode(bottomState))) return true;
            return props.canHoldAnyFluid(bottomState);  // canHoldFluid: && canHoldSpecificFluid (true)
        }

        /** {@code SpreadContext.isHole}: reads straight from the level, below the position. */
        private boolean isHole(int x, int y, int z) {
            return isWaterHole(read(x, y, z), x, y - 1, z, read(x, y - 1, z));
        }

        /**
         * {@code FlowingFluid.getSpread}: per horizontal direction (indexed by 3D data value),
         * the fluid code to spread, or -1. {@code SpreadContext}'s caches are not modelled —
         * nothing is written during getSpread, so a cached read equals a fresh one.
         */
        private int[] getSpread(int x, int y, int z, int state) {
            int lowest = 1000;
            int[] result = { -1, -1, -1, -1, -1, -1 };
            for (int d : HORIZONTAL) {
                int tx = x + STEP_X[d], tz = z + STEP_Z[d];
                int testState = read(tx, y, tz);
                int testFluid = props.fluidCode(testState);
                if (canMaybePassThrough(state, testState)) {
                    int newFluid = newLiquid(tx, y, tz, testState);
                    int distance = isHole(tx, y, tz)
                        ? 0
                        : slopeDistance(tx, y, tz, 1, OPPOSITE[d], testState);
                    if (distance < lowest) Arrays.fill(result, -1);
                    if (distance <= lowest) {
                        if (canBeReplacedWith(testFluid, newFluid, d)) result[d] = newFluid;
                        lowest = distance;
                    }
                }
            }
            return result;
        }

        /** {@code FlowingFluid.getSlopeDistance}. */
        private int slopeDistance(int x, int y, int z, int pass, int from, int state) {
            int lowest = 1000;
            for (int d : HORIZONTAL) {
                if (d == from) continue;
                int tx = x + STEP_X[d], tz = z + STEP_Z[d];
                int testState = read(tx, y, tz);
                // canPassThrough = canMaybePassThrough && canHoldSpecificFluid (always true here)
                if (canMaybePassThrough(state, testState)) {
                    if (isHole(tx, y, tz)) return pass;
                    if (pass < props.slopeFindDistance()) {
                        int v = slopeDistance(tx, y, tz, pass + 1, OPPOSITE[d], testState);
                        if (v < lowest) lowest = v;
                    }
                }
            }
            return lowest;
        }
    }
}
