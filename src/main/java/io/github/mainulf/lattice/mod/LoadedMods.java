package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.PhaseScheduler;

import java.util.List;

/** The frozen result of {@link ModLoader}: mods in init order and their system registrations. */
public final class LoadedMods implements AutoCloseable {

    public static final LoadedMods EMPTY = new LoadedMods(List.of(), List.of(), null);

    private final List<ModManifest> mods;
    private final List<ModSystemSpec> systems;
    private final AutoCloseable owned;

    LoadedMods(List<ModManifest> mods, List<ModSystemSpec> systems, AutoCloseable owned) {
        this.mods = List.copyOf(mods);
        this.systems = List.copyOf(systems);
        this.owned = owned;
    }

    public List<ModManifest> mods() { return mods; }

    public List<ModSystemSpec> systems() { return systems; }

    /**
     * Register a fresh instance of every mod system on {@code scheduler}, then validate the
     * scheduler's full system set — an intra-phase conflict (mod/mod or mod/engine) throws here.
     */
    public void install(PhaseScheduler scheduler) {
        for (ModSystemSpec s : systems) {
            scheduler.register(s.id(), s.factory().get(), s.access(), s.phase(), s.priority());
        }
        scheduler.validate();
    }

    @Override
    public void close() throws Exception {
        if (owned != null) owned.close();
    }
}
