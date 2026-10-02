package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.ComponentStore;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.PhaseScheduler;
import io.github.mainulf.lattice.ecs.Position;
import io.github.mainulf.lattice.ecs.Velocity;
import io.github.mainulf.lattice.ecs.WorldStateHasher;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** §3 mod loader: discovery/load order must never reach world state; misconfiguration fails at startup. */
class ModLoaderTest {

    private static final Path JARS = Path.of(System.getProperty("lattice.test.modJarDir", "build/testmods"));
    private static final Path WIND = JARS.resolve("wind.jar");
    private static final Path DRIFT = JARS.resolve("drift.jar");

    private static ModManifest manifest(String id, Class<?> entry, String... deps) {
        return new ModManifest(id, "1", entry.getName(), List.of(deps), Path.of(id));
    }

    private static LoadedMods init(ModManifest... ms) {
        return ModLoader.initialize(List.of(ms), ModLoaderTest.class.getClassLoader(), null);
    }

    // ── Real jars ─────────────────────────────────────────────────────────────

    @Test
    void jars_loadInDependencyOrder_throughOneSharedClassLoader() throws Exception {
        assertThrows(ClassNotFoundException.class,
            () -> Class.forName("io.github.mainulf.lattice.testmods.wind.Wind"),
            "test mods must come from the jars, not the test classpath");
        try (LoadedMods mods = ModLoader.loadJars(List.of(DRIFT, WIND), getClass().getClassLoader())) {
            assertEquals(List.of("wind", "drift"), mods.mods().stream().map(ModManifest::id).toList());
            assertEquals(List.of("wind:gust", "drift:push"), mods.systems().stream().map(ModSystemSpec::id).toList());
        }
    }

    /** Per-tick Position hashes of 16 entities under the wind+drift mods. */
    private static long[] run(List<Path> jars, int cores) throws Exception {
        try (LoadedMods mods = ModLoader.loadJars(jars, ModLoaderTest.class.getClassLoader())) {
            ComponentStore store = new ComponentStore();
            for (long e = 1; e <= 16; e++) store.spawn(e, new Position(e, 0, -e));
            try (PhaseScheduler s = new PhaseScheduler(store)) {
                s.setParallelism(cores);
                mods.install(s);
                long[] log = new long[20];
                for (int t = 0; t < log.length; t++) {
                    s.tick();
                    log[t] = WorldStateHasher.hash(store, Position.class);
                }
                return log;
            }
        }
    }

    @Test
    void worldState_invariantToJarOrder_andCoreCount() throws Exception {
        long[] ref = run(List.of(WIND, DRIFT), 1);
        assertNotEquals(ref[0], ref[ref.length - 1], "mods must actually move entities");
        assertArrayEquals(ref, run(List.of(DRIFT, WIND), 1));
        assertArrayEquals(ref, run(List.of(WIND, DRIFT), 4));
        assertArrayEquals(ref, run(List.of(DRIFT, WIND), 4));
    }

    // ── Ordering ─────────────────────────────────────────────────────────────

    @Test
    void resolveOrder_isTopologicalWithIdTieBreak_forEveryInputPermutation() {
        List<ModManifest> ms = List.of(manifest("z", Noop.class), manifest("b", Noop.class, "a"),
            manifest("c", Noop.class), manifest("a", Noop.class, "z"));
        List<String> expected = List.of("c", "z", "a", "b");
        for (List<ModManifest> perm : permutations(ms)) {
            assertEquals(expected, ModLoader.resolveOrder(perm).stream().map(ModManifest::id).toList());
        }
    }

    private static <T> List<List<T>> permutations(List<T> xs) {
        if (xs.isEmpty()) return List.of(List.of());
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < xs.size(); i++) {
            List<T> rest = new ArrayList<>(xs);
            T head = rest.remove(i);
            for (List<T> p : permutations(rest)) {
                List<T> l = new ArrayList<>(List.of(head));
                l.addAll(p);
                out.add(l);
            }
        }
        return out;
    }

    // ── Startup errors ───────────────────────────────────────────────────────

    @Test
    void duplicateId_missingDependency_cycle_allFailAtStartup() {
        assertTrue(assertThrows(IllegalStateException.class,
            () -> init(manifest("a", Noop.class), manifest("a", Noop.class))).getMessage().contains("Duplicate mod id"));
        assertTrue(assertThrows(IllegalStateException.class,
            () -> init(manifest("a", Noop.class, "ghost"))).getMessage().contains("missing mod 'ghost'"));
        assertTrue(assertThrows(IllegalStateException.class,
            () -> init(manifest("a", Noop.class, "b"), manifest("b", Noop.class, "a"), manifest("c", Noop.class)))
            .getMessage().contains("cycle among [a, b]"));
        assertThrows(IllegalArgumentException.class, () -> manifest("Bad-Id", Noop.class));
    }

    @Test
    void intraPhaseConflictBetweenMods_failsAtLoad_namingBoth() {
        String msg = assertThrows(IllegalStateException.class,
            () -> init(manifest("alpha", WritesPosition.class), manifest("beta", WritesPosition.class))).getMessage();
        assertTrue(msg.contains("alpha:w") && msg.contains("beta:w"), msg);
    }

    @Test
    void conflictWithEngineSystem_failsAtInstall() {
        LoadedMods mods = init(manifest("alpha", WritesPosition.class));
        try (PhaseScheduler s = new PhaseScheduler(new ComponentStore())) {
            s.register("live-movement", (v, c) -> {}, Access.builder().writes(Position.class).build(), Phase.MOVEMENT, 50);
            String msg = assertThrows(IllegalStateException.class, () -> mods.install(s)).getMessage();
            assertTrue(msg.contains("alpha:w") && msg.contains("live-movement"), msg);
        }
    }

    @Test
    void registrationAfterInit_andDuplicateName_throw() {
        init(manifest("late", Stash.class));
        assertThrows(IllegalStateException.class, () -> Stash.ctx.registerSystem("x", () -> (v, c) -> {},
            Access.builder().build(), Phase.AI, 0));
        assertTrue(assertThrows(IllegalStateException.class, () -> init(manifest("dup", Twice.class)))
            .getMessage().contains("dup:s"));
    }

    @Test
    void kotlinAccessWithoutJvmField_failsNamingTheMod() {
        String msg = assertThrows(IllegalStateException.class,
            () -> init(manifest("kt", NoJvmFieldMod.class))).getMessage();
        assertTrue(msg.contains("'kt'") && msg.contains("@JvmField"), msg);
    }

    @Test
    void entrypointNotALatticeMod_fails() {
        assertThrows(IllegalStateException.class, () -> init(manifest("x", String.class)));
    }

    // ── Fixtures ─────────────────────────────────────────────────────────────

    public static final class Noop implements LatticeMod {
        @Override public void init(ModContext ctx) {}
    }

    public static final class WritesPosition implements LatticeMod {
        @Override public void init(ModContext ctx) {
            ctx.registerSystem("w", () -> (v, c) -> {},
                Access.builder().reads(Velocity.class).writes(Position.class).build(), Phase.MOVEMENT, 0);
        }
    }

    public static final class Stash implements LatticeMod {
        static ModContext ctx;
        @Override public void init(ModContext c) { ctx = c; }
    }

    public static final class Twice implements LatticeMod {
        @Override public void init(ModContext ctx) {
            for (int i = 0; i < 2; i++) ctx.registerSystem("s", () -> (v, c) -> {}, Access.builder().build(), Phase.AI, 0);
        }
    }

}
