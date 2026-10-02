package io.github.mainulf.lattice.ecs;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B2 / §2.7: game rules are frozen per tick. Systems read {@link View#gameRules()}, a snapshot
 * taken on the global thread before the tick — never live mutable host state.
 */
class GameRuleSnapshotTest {

    record Seen(int value) implements Component {}

    private static Region region(long id, long entity) {
        ComponentStore store = new ComponentStore();
        store.spawn(entity, new Seen(-1));
        Region r = new Region(id, store, new PhaseScheduler(store));
        r.scheduler().register("readRule", (view, commit) -> {
            for (long e : view.query(Seen.class)) commit.set(e, new Seen(view.gameRules().getInt("randomTickSpeed")));
        }, Access.builder().reads(Seen.class).writes(Seen.class).build(), Phase.AI, 0);
        return r;
    }

    @Test
    void snapshotIsCopiedAtFreeze_laterHostMutationInvisible() {
        Map<String, Integer> live = new HashMap<>(Map.of("randomTickSpeed", 3));
        GameRuleSnapshot frozen = GameRuleSnapshot.of(live);
        live.put("randomTickSpeed", 99);
        assertEquals(3, frozen.getInt("randomTickSpeed"));
        assertThrows(UnsupportedOperationException.class, () -> frozen.values().put("x", 1));
    }

    @Test
    void unknownRule_throws_andBooleanIsNonZero() {
        GameRuleSnapshot s = GameRuleSnapshot.of(Map.of("mobGriefing", 1, "doFireTick", 0));
        assertTrue(s.getBoolean("mobGriefing"));
        assertFalse(s.getBoolean("doFireTick"));
        assertThrows(IllegalArgumentException.class, () -> s.getInt("noSuchRule"));
        assertSame(GameRuleSnapshot.EMPTY, new View() {
            public <C extends Component> C get(long e, Class<C> t) { return null; }
            public boolean has(long e, Class<? extends Component> t) { return false; }
            @SafeVarargs public final long[] query(Class<? extends Component>... t) { return new long[0]; }
            public LatticeRng rng() { return null; }
        }.gameRules());
    }

    @Test
    void everyRegion_includingOneSplitOffLater_seesTheTickSnapshot() {
        try (RegionCoordinator coord = new RegionCoordinator()) {
            Region r0 = region(0L, 1L);
            Region r1 = region(1L, 2L);
            coord.addRegion(r0);
            coord.addRegion(r1);
            coord.setParallelism(2);

            coord.setGameRules(GameRuleSnapshot.of(Map.of("randomTickSpeed", 3)));
            coord.tick();
            assertEquals(3, r0.store().get(1L, Seen.class).value());
            assertEquals(3, r1.store().get(2L, Seen.class).value());

            // A region created after setGameRules still reads the current snapshot.
            Region r2 = region(2L, 3L);
            coord.addRegion(r2);
            coord.setGameRules(GameRuleSnapshot.of(Map.of("randomTickSpeed", 7)));
            coord.tick();
            assertEquals(7, r0.store().get(1L, Seen.class).value());
            assertEquals(7, r2.store().get(3L, Seen.class).value());
        }
    }
}
