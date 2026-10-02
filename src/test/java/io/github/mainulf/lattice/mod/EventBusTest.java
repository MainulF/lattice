package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.BlockPos;
import io.github.mainulf.lattice.ecs.BlockUpdateEntry;
import io.github.mainulf.lattice.ecs.BlockUpdatePartitioner;
import io.github.mainulf.lattice.ecs.Component;
import io.github.mainulf.lattice.ecs.ComponentStore;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.PhaseScheduler;
import io.github.mainulf.lattice.ecs.Position;
import io.github.mainulf.lattice.ecs.Region;
import io.github.mainulf.lattice.ecs.RegionCoordinator;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** §2.8 event bus + §2.5(b) partition hook, through the mod loader. */
class EventBusTest {

    private static ModManifest manifest(String id, Class<?> entry, String... deps) {
        return new ModManifest(id, "1", entry.getName(), List.of(deps), Path.of(id));
    }

    private static LoadedMods init(List<ModManifest> ms) {
        return ModLoader.initialize(ms, EventBusTest.class.getClassLoader(), null);
    }

    // ── Decision events ──────────────────────────────────────────────────────

    static final DecisionEvent<String, Integer> VALUE = DecisionEvent.of("test:value");

    /** aaa depends on zzz, so init order is mmm, zzz, aaa — handler order must still be (priority, modId). */
    public static final class Aaa implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.onDecision(VALUE, 0, (v, c, x) -> x * 2); }
    }
    public static final class Zzz implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.onDecision(VALUE, 0, (v, c, x) -> x + 1); }
    }
    public static final class Mmm implements LatticeMod {
        @Override public void init(ModContext ctx) {
            ctx.onDecision(VALUE, -1, (v, c, x) -> x * 10);
            ctx.onDecision(VALUE, 5, (v, c, x) -> x - 3);   // same mod, later priority
        }
    }

    @Test
    void decisionHandlers_foldInPriorityThenModIdOrder_notInitOrder_forEveryDiscoveryOrder() {
        List<ModManifest> ms = List.of(manifest("aaa", Aaa.class, "zzz"), manifest("zzz", Zzz.class),
            manifest("mmm", Mmm.class));
        for (List<ModManifest> perm : List.of(ms, List.of(ms.get(2), ms.get(1), ms.get(0)),
                List.of(ms.get(1), ms.get(0), ms.get(2)))) {
            LoadedMods mods = init(perm);
            assertEquals(List.of("mmm", "zzz", "aaa"), mods.mods().stream().map(ModManifest::id).toList());
            assertEquals(List.of("mmm", "aaa", "zzz", "mmm"), mods.events().handlerOrder(VALUE));
            // ((1 * 10) * 2 + 1) - 3; init order would give ((1 * 10) + 1) * 2 - 3 = 19
            assertEquals(18, mods.events().decide(VALUE, null, "ctx", 1));
        }
        assertEquals(7, LoadedMods.EMPTY.events().decide(VALUE, null, "ctx", 7), "no handlers = identity");
    }

    public static final class Late implements LatticeMod {
        static ModContext ctx;
        @Override public void init(ModContext c) { ctx = c; }
    }

    @Test
    void subscribeAfterInit_andDecideBeforeFreeze_throw() {
        init(List.of(manifest("late", Late.class)));
        assertThrows(IllegalStateException.class, () -> Late.ctx.onDecision(VALUE, 0, (v, c, x) -> x));
        assertThrows(IllegalStateException.class, () -> new EventBus().decide(VALUE, null, "", 0));
        assertThrows(IllegalArgumentException.class, () -> DecisionEvent.of("no-namespace"));
    }

    // ── Observation events ───────────────────────────────────────────────────

    public record Evt(int v) implements Comparable<Evt> {
        @Override public int compareTo(Evt o) { return Integer.compare(v, o.v); }
    }
    public record Echo(int v) {}
    public record Last(int v) implements Component {}
    public record Count(int n) implements Component {}

    /** Last(v) on entity 1 per event (last writer wins ⇒ order-visible); forwards an Echo per call. */
    public static final class Observer implements LatticeMod {
        @Override public void init(ModContext ctx) {
            ctx.onObservation("watch", Evt.class, Access.builder().reads(Position.class).writes(Last.class).build(),
                Phase.AI, 0, (view, commit, e) -> {
                    commit.set(1L, new Last(e.v()));
                    commit.message(1L, new Echo(e.v()));
                });
        }
    }

    @Test
    void observation_deliveredOncePerRegionPerTick_inNaturalOrder_evenWhenChunkedAcrossCores() throws Exception {
        LoadedMods mods = init(List.of(manifest("obs", Observer.class)));
        ComponentStore s0 = new ComponentStore();
        for (long e = 1; e <= 8; e++) s0.spawn(e, new Position(e, 0, 0));
        ComponentStore s1 = new ComponentStore();
        s1.spawn(100L, new Count(0));
        try (RegionCoordinator coord = new RegionCoordinator()) {
            PhaseScheduler p0 = new PhaseScheduler(s0);
            PhaseScheduler p1 = new PhaseScheduler(s1);
            p0.setParallelism(4); // 8 matching entities → 4 chunks if the handler were chunked
            int[] tick = {0};
            p1.register("sender", (v, c) -> {
                if (++tick[0] == 1) { c.message(0L, new Evt(5)); c.message(0L, new Evt(3)); }
            }, Access.OPAQUE, Phase.INPUT, 0);
            p1.register("counter", (v, c) -> {
                int n = (int) v.inbox().stream().filter(Echo.class::isInstance).count();
                if (n > 0) c.set(100L, new Count(n));
            }, Access.OPAQUE, Phase.INPUT, 1);
            mods.install(p0);
            mods.install(p1);
            coord.addRegion(new Region(0L, s0, p0));
            coord.addRegion(new Region(1L, s1, p1));
            for (int t = 0; t < 3; t++) coord.tick();
            assertEquals(5, s0.get(1L, Last.class).v(), "events must be handled in natural order (3 then 5)");
            assertEquals(2, s1.get(100L, Count.class).n(), "each event handled exactly once");
            p0.close();
            p1.close();
        }
    }

    // ── Partition hook ───────────────────────────────────────────────────────

    public static final class PartA implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.setBlockUpdatePartitioner(BlockUpdatePartitioner.IDENTITY); }
    }
    public static final class PartB implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.setBlockUpdatePartitioner(BlockUpdatePartitioner.IDENTITY); }
    }

    @Test
    void twoModPartitioners_failNamingBoth() {
        String msg = assertThrows(IllegalStateException.class,
            () -> init(List.of(manifest("pa", PartA.class), manifest("pb", PartB.class)))).getMessage();
        assertTrue(msg.contains("'pa'") && msg.contains("'pb'"), msg);
        assertTrue(init(List.of(manifest("pa", PartA.class))).hasPartitioner());
    }

    @Test
    void partitionerThatDropsOrDuplicatesUpdates_isCaught() {
        List<BlockUpdateEntry> in = new ArrayList<>();
        for (int x = 0; x < 4; x++) in.add(new BlockUpdateEntry(new BlockPos(x, 0, 0), null));
        // by parity: a valid partition
        BlockUpdatePartitioner parity = u -> List.of(
            u.stream().filter(e -> e.pos().x() % 2 == 0).toList(),
            u.stream().filter(e -> e.pos().x() % 2 != 0).toList());
        assertEquals(2, LoadedMods.checked(parity).partition(in).size());
        assertThrows(IllegalStateException.class,
            () -> LoadedMods.checked(u -> List.of(u.subList(0, 3))).partition(in));
        assertThrows(IllegalStateException.class,
            () -> LoadedMods.checked(u -> List.of(u, List.of(u.get(0)))).partition(in));
        assertThrows(IllegalStateException.class,
            () -> LoadedMods.checked(u -> List.of(List.of(u.get(1), u.get(0)), u.subList(2, 4))).partition(in));
    }
}
