package io.github.mainulf.lattice.mod;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** §3 M3: mod commands and lifecycle hooks are collected in init order, validated, and frozen. */
class ModHooksTest {

    static final List<String> LOG = new ArrayList<>();
    static ModContext leaked;

    private static ModManifest manifest(String id, Class<?> entry, String... deps) {
        return new ModManifest(id, "1", entry.getName(), List.of(deps), Path.of(id));
    }

    private static LoadedMods init(ModManifest... ms) {
        return ModLoader.initialize(List.of(ms), ModHooksTest.class.getClassLoader(), null);
    }

    public static final class Alpha implements LatticeMod {
        @Override public void init(ModContext ctx) {
            ctx.registerCommand("alpha", 2, inv -> { inv.reply("a:" + inv.args()); return 1; });
            ctx.onServerStarted(s -> LOG.add("alpha started"));
            ctx.onTickEnd(s -> LOG.add("alpha tick " + s.tick()));
            ctx.onServerStopping(s -> LOG.add("alpha stopping"));
            leaked = ctx;
        }
    }

    public static final class Beta implements LatticeMod {
        @Override public void init(ModContext ctx) {
            ctx.registerCommand("beta", 0, inv -> 0);
            ctx.onServerStarted(s -> LOG.add("beta started"));
        }
    }

    public static final class AlsoAlpha implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.registerCommand("alpha", 0, inv -> 0); }
    }

    public static final class BadPermission implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.registerCommand("x", 7, inv -> 0); }
    }

    public static final class BadName implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.registerCommand("Not Valid", 0, inv -> 0); }
    }

    public static final class Throws implements LatticeMod {
        @Override public void init(ModContext ctx) { ctx.onServerStarted(s -> { throw new RuntimeException("boom"); }); }
    }

    private static final ServerInfo INFO = new ServerInfo() {
        @Override public long tick() { return 7; }
        @Override public int regions() { return 1; }
        @Override public int schedulerCores() { return 1; }
        @Override public int ecsEntities() { return 0; }
        @Override public long lastStepNanos() { return 0; }
        @Override public List<String> mods() { return List.of(); }
    };

    @Test
    void hooksAndCommands_collectedInDependencyOrder_notDiscoveryOrder() {
        LOG.clear();
        // beta depends on alpha: alpha's hooks must run first even though beta is listed first.
        LoadedMods mods = init(manifest("beta", Beta.class, "alpha"), manifest("alpha", Alpha.class));
        assertEquals(List.of("alpha", "beta"), mods.hooks().commands().stream().map(ModCommand::name).toList());
        assertEquals(2, mods.hooks().commands().get(0).permission());
        ModHooks.fire(mods.hooks().started(), INFO, "server-started");
        ModHooks.fire(mods.hooks().tickEnd(), INFO, "tick-end");
        ModHooks.fire(mods.hooks().stopping(), INFO, "server-stopping");
        assertEquals(List.of("alpha started", "beta started", "alpha tick 7", "alpha stopping"), LOG);
    }

    @Test
    void registrationAfterInit_throws() {
        init(manifest("alpha", Alpha.class));
        assertThrows(IllegalStateException.class, () -> leaked.registerCommand("late", 0, inv -> 0));
        assertThrows(IllegalStateException.class, () -> leaked.onTickEnd(s -> {}));
    }

    @Test
    void duplicateCommandAcrossMods_isAStartupError() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> init(manifest("alpha", Alpha.class), manifest("other", AlsoAlpha.class)));
        assertTrue(e.getMessage().contains("'/alpha'"), e.getMessage());
    }

    @Test
    void badPermissionOrName_rejected() {
        assertThrows(IllegalArgumentException.class, () -> init(manifest("bad", BadPermission.class)));
        assertThrows(IllegalArgumentException.class, () -> init(manifest("bad", BadName.class)));
    }

    @Test
    void failingHook_namesTheMod() {
        LoadedMods mods = init(manifest("thrower", Throws.class));
        IllegalStateException e = assertThrows(IllegalStateException.class,
            () -> ModHooks.fire(mods.hooks().started(), INFO, "server-started"));
        assertTrue(e.getMessage().contains("'thrower'"), e.getMessage());
    }

    @Test
    void noMods_noHooks() {
        assertSame(ModHooks.EMPTY, LoadedMods.EMPTY.hooks());
    }
}
