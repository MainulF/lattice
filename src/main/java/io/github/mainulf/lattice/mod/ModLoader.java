package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.BlockUpdatePartitioner;
import io.github.mainulf.lattice.ecs.ComponentStore;
import io.github.mainulf.lattice.ecs.LatticeRng;
import io.github.mainulf.lattice.ecs.LatticeSystem;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.PhaseScheduler;
import io.github.mainulf.lattice.ecs.SystemDef;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Discovers, orders and initialises mods (§3). The one new input a loader brings — which jars
 * exist and in what order the filesystem lists them — must never reach world state, so:
 * <ul>
 *   <li>init order is a topological sort of {@code depends}, ties broken by mod id;</li>
 *   <li>system ids are namespaced {@code modId:name}; the scheduler's RNG key and same-priority
 *       tie-break are those ids, never registration order;</li>
 *   <li>all mod jars share one class loader, so a component class defined by one mod is the
 *       same {@code Class} for every mod (per-mod loaders would make store lookups miss);</li>
 *   <li>a duplicate id, a missing dependency, a cycle, an intra-phase access conflict, or a
 *       registration after init are startup errors.</li>
 * </ul>
 */
public final class ModLoader {

    private ModLoader() {}

    /** Load every {@code *.jar} in {@code modsDir}. A missing directory is an error. */
    public static LoadedMods load(Path modsDir, ClassLoader parent) {
        if (!Files.isDirectory(modsDir)) {
            throw new IllegalArgumentException("Mods directory does not exist: " + modsDir);
        }
        List<Path> jars;
        try (Stream<Path> s = Files.list(modsDir)) {
            jars = s.filter(p -> p.getFileName().toString().endsWith(".jar")).sorted().toList();
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot list " + modsDir, e);
        }
        return loadJars(jars, parent);
    }

    /** Load the given jars (any order — the result does not depend on it). */
    public static LoadedMods loadJars(List<Path> jars, ClassLoader parent) {
        List<ModManifest> ordered = resolveOrder(jars.stream().map(ModManifest::read).toList());
        URL[] urls = new URL[ordered.size()];
        for (int i = 0; i < urls.length; i++) {
            try { urls[i] = ordered.get(i).source().toUri().toURL(); }
            catch (MalformedURLException e) { throw new IllegalArgumentException(e); }
        }
        URLClassLoader cl = new URLClassLoader("lattice-mods", urls, parent);
        try {
            return initialize(ordered, cl, cl);
        } catch (RuntimeException e) {
            try { cl.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    /**
     * Dependency order, ties broken by mod id (Kahn's algorithm over a sorted ready set).
     * The input order is irrelevant to the result.
     */
    public static List<ModManifest> resolveOrder(Collection<ModManifest> manifests) {
        Map<String, ModManifest> byId = new HashMap<>();
        for (ModManifest m : manifests) {
            ModManifest prev = byId.putIfAbsent(m.id(), m);
            if (prev != null) {
                throw new IllegalStateException("Duplicate mod id '" + m.id() + "': "
                    + prev.source() + " and " + m.source());
            }
        }
        Map<String, Integer> pending = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>();
        for (ModManifest m : byId.values()) {
            Set<String> deps = new HashSet<>(m.depends());
            for (String d : deps) {
                if (!byId.containsKey(d)) {
                    throw new IllegalStateException("Mod '" + m.id() + "' depends on missing mod '" + d + "'");
                }
                dependents.computeIfAbsent(d, k -> new ArrayList<>()).add(m.id());
            }
            pending.put(m.id(), deps.size());
        }
        TreeSet<String> ready = new TreeSet<>();
        pending.forEach((id, n) -> { if (n == 0) ready.add(id); });
        List<ModManifest> out = new ArrayList<>(byId.size());
        while (!ready.isEmpty()) {
            String id = ready.pollFirst();
            out.add(byId.get(id));
            for (String dep : dependents.getOrDefault(id, List.of())) {
                if (pending.merge(dep, -1, Integer::sum) == 0) ready.add(dep);
            }
        }
        if (out.size() != byId.size()) {
            TreeSet<String> stuck = new TreeSet<>(byId.keySet());
            out.forEach(m -> stuck.remove(m.id()));
            throw new IllegalStateException("Mod dependency cycle among " + stuck);
        }
        return out;
    }

    /**
     * Initialise {@code manifests} (any order) with entrypoints loaded from {@code cl}, then
     * freeze and validate. {@code owned} is closed by {@link LoadedMods#close()} (may be null).
     */
    public static LoadedMods initialize(Collection<ModManifest> manifests, ClassLoader cl, AutoCloseable owned) {
        LatticeRng.assertNotInSystemThread();
        List<ModManifest> ordered = resolveOrder(manifests);
        Shared shared = new Shared();
        List<Registrar> registrars = new ArrayList<>();
        for (ModManifest m : ordered) {
            LatticeMod mod = instantiate(m, cl);
            Registrar ctx = new Registrar(m.id(), shared);
            registrars.add(ctx);
            mod.init(ctx);
        }
        registrars.forEach(Registrar::freeze);
        shared.bus.freeze();
        LoadedMods loaded = new LoadedMods(ordered, shared.systems, shared.bus, shared.partitioner,
            new ModHooks(List.copyOf(shared.commands.values()), shared.started, shared.stopping, shared.tickEnd), owned);
        // Mod-vs-mod conflicts fail here, naming both namespaced ids; mod-vs-engine conflicts
        // fail when the host installs into a scheduler that already holds engine systems.
        try (PhaseScheduler probe = new PhaseScheduler(new ComponentStore())) {
            loaded.install(probe);
        }
        return loaded;
    }

    private static LatticeMod instantiate(ModManifest m, ClassLoader cl) {
        try {
            Class<?> c = Class.forName(m.entrypoint(), true, cl);
            if (!LatticeMod.class.isAssignableFrom(c)) {
                throw new IllegalStateException("Mod '" + m.id() + "' entrypoint " + c.getName()
                    + " does not implement " + LatticeMod.class.getName());
            }
            try {
                return (LatticeMod) c.getField("INSTANCE").get(null); // Kotlin object
            } catch (NoSuchFieldException e) {
                return (LatticeMod) c.getDeclaredConstructor().newInstance();
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Mod '" + m.id() + "': cannot instantiate entrypoint "
                + m.entrypoint(), e);
        }
    }

    /** State every mod's {@link Registrar} writes into during init. */
    private static final class Shared {
        final List<ModSystemSpec> systems = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
        final EventBus bus = new EventBus();
        BlockUpdatePartitioner partitioner;
        String partitionerMod;
        final java.util.LinkedHashMap<String, ModCommand> commands = new java.util.LinkedHashMap<>();
        final List<ModHooks.Hook> started = new ArrayList<>();
        final List<ModHooks.Hook> stopping = new ArrayList<>();
        final List<ModHooks.Hook> tickEnd = new ArrayList<>();
    }

    /** The {@link ModContext} handed to one mod's init; frozen afterwards. */
    static final class Registrar implements ModContext {
        private final String modId;
        private final Shared shared;
        private boolean frozen;

        Registrar(String modId, Shared shared) {
            this.modId = modId;
            this.shared = shared;
        }

        void freeze() { frozen = true; }

        private void checkOpen(String what) {
            if (frozen) {
                throw new IllegalStateException("Mod '" + modId + "' " + what
                    + " after init — registries are frozen (§2.7)");
            }
        }

        @Override public String getModId() { return modId; }

        @Override public EventBus getEvents() { return shared.bus; }

        @Override
        public void registerSystem(String name, Supplier<LatticeSystem> factory, Access access, Phase phase, int priority) {
            add(name, factory, access, phase, priority, false);
        }

        private void add(String name, Supplier<LatticeSystem> factory, Access access, Phase phase, int priority, boolean once) {
            checkOpen("registered system '" + name + "'");
            if (!ModManifest.ID.matcher(name).matches()) {
                throw new IllegalArgumentException("Mod '" + modId + "': bad system name '" + name + "'");
            }
            String id = modId + ":" + name;
            if (!shared.ids.add(id)) throw new IllegalStateException("Duplicate system id '" + id + "'");
            shared.systems.add(new ModSystemSpec(id, modId, factory, access, phase, priority, once));
        }

        @Override
        public void registerSystem(String name, Supplier<LatticeSystem> factory) {
            Class<?> cls = factory.get().getClass();
            SystemDef def = cls.getAnnotation(SystemDef.class);
            if (def == null) {
                throw new IllegalArgumentException("Mod '" + modId + "': " + cls.getName() + " is missing @SystemDef");
            }
            Access access;
            try {
                access = PhaseScheduler.accessOf(cls);
            } catch (IllegalStateException e) {
                throw new IllegalStateException("Mod '" + modId + "': " + e.getMessage(), e);
            }
            registerSystem(name, factory, access, def.phase(), def.priority());
        }

        @Override
        public <C, T> void onDecision(DecisionEvent<C, T> event, int priority, DecisionHandler<C, T> handler) {
            checkOpen("subscribed to " + event.id());
            shared.bus.subscribe(modId, event, priority, handler);
        }

        @Override
        public <E extends Comparable<? super E>> void onObservation(String name, Class<E> type, Access access, Phase phase,
                                                           int priority, ObservationHandler<E> handler) {
            if (access.isOpaque()) {
                throw new IllegalArgumentException("Mod '" + modId + "': observation handler '" + name
                    + "' must declare its access");
            }
            add(name, () -> (view, commit) -> {
                List<E> events = new ArrayList<>();
                for (Object o : view.inbox()) if (type.isInstance(o)) events.add(type.cast(o));
                events.sort(null);
                for (E e : events) handler.observe(view, commit, e);
            }, access, phase, priority, true);
        }

        @Override
        public void setBlockUpdatePartitioner(BlockUpdatePartitioner partitioner) {
            checkOpen("set a block-update partitioner");
            if (shared.partitioner != null) {
                throw new IllegalStateException("Mods '" + shared.partitionerMod + "' and '" + modId
                    + "' both set a block-update partitioner; at most one may");
            }
            shared.partitioner = partitioner;
            shared.partitionerMod = modId;
        }

        @Override
        public void registerCommand(String name, int permission, CommandHandler handler) {
            checkOpen("registered command '/" + name + "'");
            if (!ModManifest.ID.matcher(name).matches()) {
                throw new IllegalArgumentException("Mod '" + modId + "': bad command name '" + name + "'");
            }
            if (permission < 0 || permission > 4) {
                throw new IllegalArgumentException("Mod '" + modId + "': command '/" + name
                    + "' permission must be 0..4, got " + permission);
            }
            ModCommand prev = shared.commands.putIfAbsent(name, new ModCommand(name, modId, permission, handler));
            if (prev != null) {
                throw new IllegalStateException("Mods '" + prev.modId() + "' and '" + modId
                    + "' both register command '/" + name + "'");
            }
        }

        @Override
        public void onServerStarted(LifecycleHandler handler) {
            checkOpen("added a server-started hook");
            shared.started.add(new ModHooks.Hook(modId, handler));
        }

        @Override
        public void onServerStopping(LifecycleHandler handler) {
            checkOpen("added a server-stopping hook");
            shared.stopping.add(new ModHooks.Hook(modId, handler));
        }

        @Override
        public void onTickEnd(LifecycleHandler handler) {
            checkOpen("added a tick-end hook");
            shared.tickEnd.add(new ModHooks.Hook(modId, handler));
        }
    }
}
