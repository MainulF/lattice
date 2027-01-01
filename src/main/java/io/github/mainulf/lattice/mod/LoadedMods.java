package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.BlockUpdateEntry;
import io.github.mainulf.lattice.ecs.BlockUpdatePartitioner;
import io.github.mainulf.lattice.ecs.PhaseScheduler;

import java.util.List;

/** The frozen result of {@link ModLoader}: mods in init order, their systems, bus and partitioner. */
public final class LoadedMods implements AutoCloseable {

    public static final LoadedMods EMPTY = empty();

    private final List<ModManifest> mods;
    private final List<ModSystemSpec> systems;
    private final EventBus bus;
    private final BlockUpdatePartitioner partitioner;
    private final ModHooks hooks;
    private final AutoCloseable owned;

    LoadedMods(List<ModManifest> mods, List<ModSystemSpec> systems, EventBus bus,
               BlockUpdatePartitioner partitioner, ModHooks hooks, AutoCloseable owned) {
        this.mods = List.copyOf(mods);
        this.systems = List.copyOf(systems);
        this.bus = bus;
        this.partitioner = partitioner == null ? null : checked(partitioner);
        this.hooks = hooks;
        this.owned = owned;
    }

    private static LoadedMods empty() {
        EventBus bus = new EventBus();
        bus.freeze();
        return new LoadedMods(List.of(), List.of(), bus, null, ModHooks.EMPTY, null);
    }

    public List<ModManifest> mods() { return mods; }

    public List<ModSystemSpec> systems() { return systems; }

    public EventBus events() { return bus; }

    /** Commands and lifecycle hooks, in mod init order. */
    public ModHooks hooks() { return hooks; }

    /** True if a mod installed a block-update partitioner. */
    public boolean hasPartitioner() { return partitioner != null; }

    /**
     * Register a fresh instance of every mod system on {@code scheduler} (and the mod
     * partitioner, if any), then validate the scheduler's full system set — an intra-phase
     * conflict (mod/mod or mod/engine) throws here.
     */
    public void install(PhaseScheduler scheduler) {
        for (ModSystemSpec s : systems) {
            if (s.once()) scheduler.registerOnce(s.id(), s.factory().get(), s.access(), s.phase(), s.priority());
            else scheduler.register(s.id(), s.factory().get(), s.access(), s.phase(), s.priority());
        }
        if (partitioner != null) scheduler.setBlockUpdatePartitioner(partitioner);
        scheduler.validate();
    }

    /**
     * The engine cannot check that a mod's partitions are independent, but it can check they
     * are a partition: every update in exactly one non-empty part, each part position-sorted.
     * A dropped or duplicated update would otherwise be a silent world-state bug.
     */
    static BlockUpdatePartitioner checked(BlockUpdatePartitioner p) {
        return updates -> {
            List<List<BlockUpdateEntry>> parts = p.partition(updates);
            java.util.IdentityHashMap<BlockUpdateEntry, Integer> left = new java.util.IdentityHashMap<>();
            for (BlockUpdateEntry u : updates) left.merge(u, 1, Integer::sum);
            int out = 0;
            for (List<BlockUpdateEntry> part : parts) {
                for (int i = 0; i < part.size(); i++) {
                    if (i > 0 && part.get(i - 1).pos().compareTo(part.get(i).pos()) > 0) {
                        throw new IllegalStateException("Mod partitioner returned an unsorted partition");
                    }
                    Integer n = left.get(part.get(i));
                    if (n == null || n == 0) {
                        throw new IllegalStateException("Mod partitioner invented or duplicated a block update");
                    }
                    left.put(part.get(i), n - 1);
                    out++;
                }
            }
            if (out != updates.size()) {
                throw new IllegalStateException("Mod partitioner dropped block updates ("
                    + updates.size() + " in, " + out + " out)");
            }
            return parts;
        };
    }

    @Override
    public void close() throws Exception {
        if (owned != null) owned.close();
    }
}
