package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * §2.5 sub-track D (fluids): {@link FluidTickResolver} against a fake, MC-free block world.
 * Every expected op sequence below is derived by hand from vanilla's {@code FlowingFluid}
 * source (26.1), not from the resolver.
 */
class FluidTickResolverTest {

    // ── Fake registry ────────────────────────────────────────────────────────
    // 0 air, 1 stone, 2 water level 0 (source), 3..9 water level 1..7 (flowing 7..1),
    // 10 water level 8 (falling 8), 11 lava (unmodelled).
    static final int AIR = 0, STONE = 1, SOURCE = 2, FALLING8 = 10, LAVA = 11;
    static final int WATER = 1, FLOWING_WATER = 2;  // fluid type IDs

    /** Water block for flowing amount {@code a} (1..7): level 8 - a. */
    static int flowingBlock(int a) { return 2 + (8 - a); }

    static final FluidProps PROPS = props();

    static FluidProps props() {
        int n = 12;
        int[] code = new int[n];
        boolean[] modelled = new boolean[n], canHold = new boolean[n], full = new boolean[n],
                  solid = new boolean[n], air = new boolean[n];
        Arrays.fill(modelled, true);
        Arrays.fill(canHold, true);
        modelled[LAVA] = false;
        canHold[STONE] = false;
        full[STONE] = true;
        solid[STONE] = true;
        air[AIR] = true;
        code[SOURCE] = FluidProps.SOURCE;
        for (int a = 1; a <= 7; a++) code[flowingBlock(a)] = FluidProps.flowing(a, false);
        code[FALLING8] = FluidProps.flowing(8, true);
        int[] legacy = new int[FluidProps.CODE_SPACE];
        Arrays.fill(legacy, -1);
        legacy[FluidProps.EMPTY] = AIR;
        legacy[FluidProps.SOURCE] = SOURCE;
        for (int a = 1; a <= 7; a++) legacy[FluidProps.flowing(a, false)] = flowingBlock(a);
        legacy[FluidProps.flowing(8, true)] = FALLING8;
        return new FluidProps(code, modelled, canHold, full, solid, air, legacy,
            WATER, FLOWING_WATER, 5, 1, 4);
    }

    /** Sparse block world: unset positions are air; x >= uncapturedFromX is uncaptured. */
    static final class World implements FluidBlockView {
        final Map<Long, Integer> blocks = new HashMap<>();
        int uncapturedFromX = Integer.MAX_VALUE;

        World set(int x, int y, int z, int s) {
            blocks.put(FluidTickResolver.posKey(x, y, z), s);
            return this;
        }

        World fill(int x0, int x1, int y, int z0, int z1, int s) {
            for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) set(x, y, z, s);
            return this;
        }

        @Override
        public int stateAt(int x, int y, int z) {
            if (x >= uncapturedFromX) return UNCAPTURED;
            return blocks.getOrDefault(FluidTickResolver.posKey(x, y, z), AIR);
        }
    }

    static long seq = 0;

    static PendingFluidTick tick(int x, int y, int z, int type) {
        return new PendingFluidTick(x, y, z, type, 0, 0, seq++);
    }

    static FluidTickResolver.Result resolve(World w, PendingFluidTick... due) {
        return FluidTickResolver.resolve(List.of(due), w, PROPS, true, false, false);
    }

    /** Stone floor at y=0; channel at y=1 between walls x=-1/x=1, closed at z=-1, open south. */
    static World channel() {
        World w = new World().fill(-8, 8, 0, -8, 8, STONE);
        for (int z = -1; z <= 8; z++) w.set(-1, 1, z, STONE).set(1, 1, z, STONE);
        return w.set(0, 1, -1, STONE);
    }

    // ── Single-tick semantics ────────────────────────────────────────────────

    @Test
    void sourceInChannelSpreadsDownTheOpenSide() {
        World w = channel().set(0, 1, 0, SOURCE);
        var r = resolve(w, tick(0, 1, 0, WATER));
        var t = r.ticks().get(0);
        assertTrue(t.modelled());
        assertEquals(List.of(new FluidOp(FluidOp.SPREAD, 0, 1, 1, flowingBlock(7), WATER, FluidTickResolver.SOUTH, 0)),
            t.ops());
    }

    @Test
    void unsupportedFlowingWaterDrainsToAir() {
        World w = new World().fill(-8, 8, 0, -8, 8, STONE).set(0, 1, 0, flowingBlock(7));
        var t = resolve(w, tick(0, 1, 0, FLOWING_WATER)).ticks().get(0);
        assertTrue(t.modelled());
        assertEquals(List.of(new FluidOp(FluidOp.SET, 0, 1, 0, AIR, -1, -1, 0)), t.ops());
    }

    @Test
    void flowingWaterRaisedByASourceIsSetAndRescheduled() {
        // flowing 5 next to a source: getNewLiquid -> 7 != 5 -> setBlock + scheduleTick(5).
        World w = channel().set(0, 1, 0, SOURCE).set(0, 1, 1, flowingBlock(5));
        var t = resolve(w, tick(0, 1, 1, FLOWING_WATER)).ticks().get(0);
        assertEquals(new FluidOp(FluidOp.SET, 0, 1, 1, flowingBlock(7), -1, -1, 0), t.ops().get(0));
        assertEquals(new FluidOp(FluidOp.SCHEDULE, 0, 1, 1, -1, FLOWING_WATER, -1, 5), t.ops().get(1));
        // ...then spreads on as a 7: amount 6 into the open side.
        assertEquals(new FluidOp(FluidOp.SPREAD, 0, 1, 2, flowingBlock(6), FLOWING_WATER, FluidTickResolver.SOUTH, 0),
            t.ops().get(2));
        assertEquals(3, t.ops().size());
    }

    @Test
    void sideSpreadFollowsTheShortestSlopeToAHole() {
        // Open stone floor with one hole at (2,0,0): east reaches it at pass 1, the others at 3.
        World w = new World().fill(-8, 8, 0, -8, 8, STONE).fill(-8, 8, -1, -8, 8, STONE)
            .set(2, 0, 0, AIR).set(0, 1, 0, SOURCE);
        var t = resolve(w, tick(0, 1, 0, WATER)).ticks().get(0);
        assertEquals(List.of(new FluidOp(FluidOp.SPREAD, 1, 1, 0, flowingBlock(7), WATER, FluidTickResolver.EAST, 0)),
            t.ops());
    }

    @Test
    void sideSpreadOnAFlatFloorGoesEveryOpenWayInEnumMapOrder() {
        // No hole anywhere: every direction ties at 1000 -> N, S, W, E (EnumMap ordinal order).
        World w = new World().fill(-8, 8, 0, -8, 8, STONE).set(0, 1, 0, SOURCE);
        var ops = resolve(w, tick(0, 1, 0, WATER)).ticks().get(0).ops();
        assertEquals(List.of(FluidTickResolver.NORTH, FluidTickResolver.SOUTH, FluidTickResolver.WEST,
            FluidTickResolver.EAST), ops.stream().map(FluidOp::direction).toList());
    }

    @Test
    void downSpreadAlsoSpreadsSidewaysOnlyWithThreeSourceNeighbours() {
        World w = new World().fill(-8, 8, -1, -8, 8, STONE).fill(-8, 8, 0, -8, 8, STONE)
            .set(0, 0, 0, AIR)
            .set(0, 1, 0, SOURCE).set(0, 1, -1, SOURCE).set(1, 1, 0, SOURCE).set(-1, 1, 0, SOURCE);
        var ops = resolve(w, tick(0, 1, 0, WATER)).ticks().get(0).ops();
        assertEquals(List.of(
            new FluidOp(FluidOp.SPREAD, 0, 0, 0, FALLING8, WATER, FluidTickResolver.DOWN, 0),
            new FluidOp(FluidOp.SPREAD, 0, 1, 1, flowingBlock(7), WATER, FluidTickResolver.SOUTH, 0)), ops);

        w.set(-1, 1, 0, AIR);  // only two source neighbours: down spread returns early
        ops = resolve(w, tick(0, 1, 0, WATER)).ticks().get(0).ops();
        assertEquals(List.of(new FluidOp(FluidOp.SPREAD, 0, 0, 0, FALLING8, WATER, FluidTickResolver.DOWN, 0)), ops);
    }

    @Test
    void tickForAFluidTypeNoLongerAtThePositionDoesNothing() {
        // ServerLevel.tickFluid: fluidState.is(type) — a source is WATER, not FLOWING_WATER.
        World w = channel().set(0, 1, 0, SOURCE);
        var t = resolve(w, tick(0, 1, 0, FLOWING_WATER)).ticks().get(0);
        assertTrue(t.modelled());
        assertEquals(List.of(), t.ops());
        assertArrayEquals(new int[] { 0, 1, 0, SOURCE }, t.reads());
    }

    // ── Serial fixpoint within a component ───────────────────────────────────

    @Test
    void laterTickInAComponentSeesEarlierTicksWrites() {
        // Tick 1 spreads a 7 into (0,1,1); tick 2 at (0,1,1) is FLOWING_WATER and must see it.
        World w = channel().set(0, 1, 0, SOURCE);
        var r = resolve(w, tick(0, 1, 0, WATER), tick(0, 1, 1, FLOWING_WATER));
        assertEquals(1, r.components());
        var second = r.ticks().get(1);
        assertTrue(second.modelled());
        assertEquals(List.of(new FluidOp(FluidOp.SPREAD, 0, 1, 2, flowingBlock(6), FLOWING_WATER,
            FluidTickResolver.SOUTH, 0)), second.ops());
        // Its read set records the state it assumed at (0,1,1): the first tick's write.
        assertTrue(containsRead(second.reads(), 0, 1, 1, flowingBlock(7)));
    }

    @Test
    void readSetHoldsEntryStartStates() {
        World w = channel().set(0, 1, 0, SOURCE).set(0, 1, 1, flowingBlock(5));
        var t = resolve(w, tick(0, 1, 1, FLOWING_WATER)).ticks().get(0);
        // (0,1,1) is rewritten to a 7 by this tick, but the read set keeps the 5 it started as.
        assertTrue(containsRead(t.reads(), 0, 1, 1, flowingBlock(5)));
        assertFalse(containsRead(t.reads(), 0, 1, 1, flowingBlock(7)));
        assertTrue(containsRead(t.reads(), 0, 1, 0, SOURCE));
        assertTrue(containsRead(t.reads(), 0, 0, 1, STONE));
    }

    // ── Fallback ─────────────────────────────────────────────────────────────

    @Test
    void unmodelledStateHandsOnlyItsOwnComponentToVanilla() {
        World w = channel().set(0, 1, 0, SOURCE)
            .fill(92, 108, 0, -8, 8, STONE).set(100, 1, 0, SOURCE).set(101, 1, 0, LAVA);
        var r = resolve(w, tick(0, 1, 0, WATER), tick(100, 1, 0, WATER));
        assertEquals(2, r.components());
        assertTrue(r.ticks().get(0).modelled());
        var lavaSide = r.ticks().get(1);
        assertFalse(lavaSide.modelled());
        assertEquals(List.of(new FluidOp(FluidOp.VANILLA_TICK, 100, 1, 0, -1, WATER, -1, 0)), lavaSide.ops());
        assertEquals(0, lavaSide.reads().length);
        assertNotNull(r.firstBail());
        assertTrue(r.firstBail().startsWith("unmodelled"), r.firstBail());
    }

    @Test
    void wholeComponentFallsBackEvenIfOnlyItsLastTickIsUnmodelled() {
        // Same component (6 apart): the first tick is fine, the second reads lava.
        World w = channel().set(0, 1, 0, SOURCE).set(5, 1, 6, SOURCE).set(6, 1, 6, LAVA);
        var r = resolve(w, tick(0, 1, 0, WATER), tick(5, 1, 6, WATER));
        assertEquals(1, r.components());
        assertFalse(r.ticks().get(0).modelled());
        assertFalse(r.ticks().get(1).modelled());
        assertEquals(2, r.fallbackCount());
    }

    @Test
    void uncapturedReadFallsBack() {
        World w = channel().set(0, 1, 0, SOURCE);
        w.uncapturedFromX = 1;  // the channel's east wall is uncaptured
        var r = resolve(w, tick(0, 1, 0, WATER));
        assertFalse(r.ticks().get(0).modelled());
        assertTrue(r.firstBail().startsWith("uncaptured"), r.firstBail());
    }

    @Test
    void forceFallbackHandsEverythingToVanillaInDrainOrder() {
        World w = channel().set(0, 1, 0, SOURCE);
        var r = FluidTickResolver.resolve(List.of(tick(0, 1, 0, WATER), tick(50, 1, 0, WATER)), w, PROPS,
            true, true, false);
        assertEquals(0, r.modelledCount());
        assertEquals(List.of(0, 50), r.ticks().stream().map(t -> t.ops().get(0).x()).toList());
        assertEquals("forced", r.firstBail());
    }

    // ── Drain order + partition invariance (§1.6) ────────────────────────────

    @Test
    void drainDueSortsByTriggerPriorityThenSeqAndLeavesTheRestQueued() {
        var a = new PendingFluidTick(0, 1, 0, WATER, 10, 0, 5);
        var b = new PendingFluidTick(1, 1, 0, WATER, 10, 0, 3);
        var c = new PendingFluidTick(2, 1, 0, WATER, 9, 0, 7);
        var d = new PendingFluidTick(3, 1, 0, WATER, 10, -1, 9);
        var notDue = new PendingFluidTick(4, 1, 0, WATER, 11, 0, 1);
        var notTicking = new PendingFluidTick(40, 1, 0, WATER, 5, 0, 2);  // chunk x=2
        List<PendingFluidTick>[] queues = queues(List.of(a, notDue), List.of(b, c, notTicking, d));
        var due = FluidTickResolver.drainDue(queues, 10, (cx, cz) -> cx != 2, FluidTickResolver.MAX_TICKS);
        assertEquals(List.of(c, d, b, a), due);
        assertEquals(List.of(notDue), queues[0]);
        assertEquals(List.of(notTicking), queues[1]);
    }

    @Test
    void drainDueRespectsTheCapAndKeepsTheOverflowQueued() {
        var a = new PendingFluidTick(0, 1, 0, WATER, 1, 0, 1);
        var b = new PendingFluidTick(1, 1, 0, WATER, 1, 0, 2);
        var c = new PendingFluidTick(2, 1, 0, WATER, 1, 0, 3);
        List<PendingFluidTick>[] queues = queues(List.of(c, a, b));
        assertEquals(List.of(a, b), FluidTickResolver.drainDue(queues, 1, (cx, cz) -> true, 2));
        assertEquals(List.of(c), queues[0]);
    }

    @Test
    void resultIsInvariantUnderRegionPartitionAndComponentOrder() {
        World w = channel().set(0, 1, 0, SOURCE).set(0, 1, 1, flowingBlock(7))
            .fill(92, 108, 0, -8, 8, STONE).set(100, 1, 0, SOURCE).set(101, 1, 0, LAVA)
            .fill(192, 208, 0, -8, 8, STONE).set(200, 1, 0, SOURCE);
        List<PendingFluidTick> all = List.of(
            new PendingFluidTick(0, 1, 0, WATER, 4, 0, 1),
            new PendingFluidTick(200, 1, 0, WATER, 5, 0, 2),
            new PendingFluidTick(100, 1, 0, WATER, 5, 0, 3),
            new PendingFluidTick(0, 1, 1, FLOWING_WATER, 5, 0, 4));

        String oneRegion = render(drainAndResolve(w, queues(new ArrayList<>(all)), false));
        String threeRegions = render(drainAndResolve(w,
            queues(List.of(all.get(3), all.get(1)), List.of(all.get(2)), List.of(all.get(0))), false));
        String reversed = render(drainAndResolve(w, queues(new ArrayList<>(all)), true));
        assertEquals(oneRegion, threeRegions);
        assertEquals(oneRegion, reversed);
        assertTrue(oneRegion.contains("VANILLA_TICK"), "the lava component must be in the comparison");
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    @SafeVarargs
    @SuppressWarnings("unchecked")
    static List<PendingFluidTick>[] queues(List<PendingFluidTick>... lists) {
        List<PendingFluidTick>[] qs = new List[lists.length];
        for (int i = 0; i < lists.length; i++) qs[i] = new ArrayList<>(lists[i]);
        return qs;
    }

    static FluidTickResolver.Result drainAndResolve(World w, List<PendingFluidTick>[] queues, boolean reverse) {
        var due = FluidTickResolver.drainDue(queues, 5, (cx, cz) -> true, FluidTickResolver.MAX_TICKS);
        return FluidTickResolver.resolve(due, w, PROPS, true, false, reverse);
    }

    static String render(FluidTickResolver.Result r) {
        StringBuilder sb = new StringBuilder();
        for (var t : r.ticks()) {
            sb.append(t.entry()).append(" c=").append(t.component()).append(" m=").append(t.modelled())
              .append(" reads=").append(Arrays.toString(t.reads())).append('\n');
            for (FluidOp op : t.ops()) {
                sb.append("  ").append(op.kind() == FluidOp.VANILLA_TICK ? "VANILLA_TICK " : "").append(op).append('\n');
            }
        }
        return sb.toString();
    }

    static boolean containsRead(int[] reads, int x, int y, int z, int s) {
        for (int i = 0; i < reads.length; i += 4) {
            if (reads[i] == x && reads[i + 1] == y && reads[i + 2] == z && reads[i + 3] == s) return true;
        }
        return false;
    }
}
