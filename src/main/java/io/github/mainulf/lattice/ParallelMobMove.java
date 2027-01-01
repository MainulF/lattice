package io.github.mainulf.lattice;

import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Parallel vanilla mob movement (Phase A, on by default via {@code -Dlattice.parallelMobs}).
 *
 * <p>Vanilla spends most of a mob's tick in {@code travel → move → collide}. During the normal
 * entity loop an eligible mob runs its AI and stops at the travel step ({@link #defer}); after the
 * loop, {@link #run} executes every deferred travel in parallel, then: (A) each mob's queued
 * shared effects serially in tick order; (B) a parallel probe that applies block effects when
 * they provably touch only the mob, and gathers its push neighbours; (C) each mob's tail (block
 * effects if not probed, freezing, pushing, drowning) serially in tick order.
 *
 * <p>Determinism: during the parallel phase a mob writes only its own fields and reads blocks
 * (unchanged during the phase) and collidable entities (boats, shulkers, ... — never deferred, so
 * stable). Everything shared — the entity-section index, waypoints, fall damage, sounds,
 * vibrations — is queued on the mob and replayed in pass A. Pass B writes only the probed mob (its
 * block effects run only if every block/fluid in its movement hull is {@link #inert}) and reads
 * positions, which nothing changes in B; the only cross-entity writes are the equal-value caches
 * {@code getInBlockState} / {@code lastClimbablePos} filled by the push predicate, whichever
 * thread runs it. Pass C re-filters the gathered neighbours. So the result does not
 * depend on how many cores ran the phase or in what order. It is NOT bit-identical to vanilla:
 * a mob's travel now runs after every mob's AI instead of right after its own (DECISIONS s65).
 */
public final class ParallelMobMove {
    public static final boolean ENABLED = System.getProperty("lattice.parallelMobs") != null;
    /** Negative control: run tails in travel-completion order — must break core-count invariance. */
    private static final boolean UNORDERED_TAIL = System.getProperty("lattice.parallelMobsUnorderedTail") != null;
    /** Schedule-invariance probe: claim work batches in a seeded random order. 0 = in order. */
    private static final long SHUFFLE = Long.getLong("lattice.parallelMobsShuffle", 0L);
    private static final int CORES = cores();
    private static final int BATCH = 16;

    private static final ClassValue<Boolean> ELIGIBLE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("travel", Vec3.class).getDeclaringClass() == LivingEntity.class
                    && type.getMethod("move", MoverType.class, Vec3.class).getDeclaringClass() == Entity.class
                    && type.getMethod("canBeCollidedWith", Entity.class).getDeclaringClass() == Entity.class
                    && !Player.class.isAssignableFrom(type);
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    /** Classes below {@code stop} declaring one of {@code names}: overrides we cannot vouch for. */
    private static boolean declaresBelow(Class<?> type, Class<?> stop, String... names) {
        for (Class<?> c = type; c != null && c != stop && c != Object.class; c = c.getSuperclass()) {
            try {
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    for (String n : names) if (m.getName().equals(n)) return true;
                }
            } catch (Throwable t) {
                return true;
            }
        }
        return false;
    }

    /** Block/fluid classes whose entity hooks are the empty defaults: stepping in or on them does nothing. */
    private static final ClassValue<Boolean> INERT = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (Block.class.isAssignableFrom(type)) return !declaresBelow(type, Block.class, "entityInside", "stepOn");
            if (Fluid.class.isAssignableFrom(type)) return !declaresBelow(type, Fluid.class, "entityInside");
            return false;
        }
    };

    /** Mob classes whose block-effect path is LivingEntity's own (B may run it). */
    private static final ClassValue<Boolean> PROBE_BLOCKS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return !declaresBelow(type, LivingEntity.class, "applyEffectsFromBlocks", "isAffectedByBlocks", "onInsideBlock",
                "isInRain", "clearFire", "setRemainingFireTicks", "isOnFire", "isFreezing", "getFireImmuneTicks", "makeBoundingBox");
        }
    };

    /** Mob classes whose pushing is LivingEntity's own (B may gather its neighbours). */
    private static final ClassValue<Boolean> PROBE_PUSH = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return !declaresBelow(type, LivingEntity.class, "pushEntities");
        }
    };

    /** True if an entity inside or on this state triggers no block or fluid hook. */
    public static boolean inert(BlockState state) {
        return INERT.get(state.getBlock().getClass()) && INERT.get(state.getFluidState().getType().getClass());
    }

    public static boolean probeBlocks(LivingEntity mob) {
        return PROBE_BLOCKS.get(mob.getClass());
    }

    public static boolean probePush(LivingEntity mob) {
        return PROBE_PUSH.get(mob.getClass());
    }

    private static ServerLevel openLevel;
    private static final List<LivingEntity> pending = new ArrayList<>();
    private static volatile boolean phaseActive;
    private static volatile Thread phaseMain;
    private static ExecutorService pool;
    /** Per mob class: travel steps seen, travel steps deferred (main thread only; for coverage reports).
     *  Counted only in tick-limited (bench/hash) runs, so production servers skip the lookup. */
    private static final boolean COUNT_BY_CLASS = System.getProperty("lattice.tickLimit") != null;
    private static final java.util.Map<String, long[]> BY_CLASS = new java.util.TreeMap<>();
    private static long deferredTotal, phaseNanos, travelNanos, blocksProbed, pushProbed;

    private ParallelMobMove() {}

    /** Implemented by the patched {@code LivingEntity} (patch-only methods are invisible to src/). */
    public interface Mover {
        /** Worker thread: the deferred travel, shared effects queued on the entity. */
        void latticeDeferredTravel();

        /** Pass A, main thread in tick order: replay the queued shared effects. */
        void latticeFlushDeferred();

        /** Pass B, worker: self-only block effects and push neighbours. Bit 1 = blocks, bit 2 = push. */
        int latticeDeferredProbe();

        /** Pass C, main thread in tick order: the rest of aiStep. */
        void latticeDeferredTail();
    }

    private static int cores() {
        int n = Integer.getInteger("lattice.mobCores", Integer.getInteger("lattice.schedCores", 1));
        return n <= 0 ? Runtime.getRuntime().availableProcessors() : n;
    }

    /** True on a thread running the parallel phase (it must never hop to the blocked main thread). */
    public static boolean onWorker() {
        if (!phaseActive) return false;
        Thread t = Thread.currentThread();
        return t instanceof Worker || t == phaseMain;
    }

    /** Main thread, before the entity loop: start collecting deferred mobs for this level. */
    public static boolean open(ServerLevel level) {
        if (!ENABLED) return false;
        openLevel = level;
        pending.clear();
        return true;
    }

    /** Main thread, from aiStep at the travel step: defer this mob's travel if it is eligible. */
    public static boolean defer(LivingEntity mob) {
        if (openLevel == null || mob.level() != openLevel) return false;
        if (!COUNT_BY_CLASS) return defer0(mob);
        long[] count = BY_CLASS.computeIfAbsent(mob.getClass().getSimpleName(), k -> new long[2]);
        count[0]++;
        boolean deferred = defer0(mob);
        if (deferred) count[1]++;
        return deferred;
    }

    private static boolean defer0(LivingEntity mob) {
        if (mob.isPassenger() || mob.isVehicle() || mob.isFallFlying() || !ELIGIBLE.get(mob.getClass())) return false;
        // The mob is in an entity-ticking chunk, so every chunk within 16 blocks is FULL; a slower
        // mob cannot read past that while moving.
        Vec3 v = mob.getDeltaMovement();
        if (v.x * v.x + v.z * v.z > 16.0) return false;
        pending.add(mob);
        return true;
    }

    /** Main thread, after the entity loop: parallel travel, then passes A (serial), B (parallel), C (serial). */
    public static void run(ServerLevel level) {
        openLevel = null;
        int n = pending.size();
        if (n == 0) return;
        long t0 = System.nanoTime();
        deferredTotal += n;
        LivingEntity[] mobs = pending.toArray(new LivingEntity[0]);
        pending.clear();
        Throwable[] errors = new Throwable[n];
        ConcurrentLinkedQueue<Integer> completion = UNORDERED_TAIL ? new ConcurrentLinkedQueue<>() : null;

        parallel(n, level.getGameTime(), i -> {
            ((Mover) mobs[i]).latticeDeferredTravel();
            if (completion != null) completion.add(i);
        }, mobs, errors);
        travelNanos += System.nanoTime() - t0;

        // Negative control: passes A and C in travel-completion order (must break core-count invariance).
        int[] order = new int[n];
        boolean[] seen = new boolean[n];
        int k = 0;
        if (completion != null) for (int i : completion) { order[k++] = i; seen[i] = true; }
        for (int i = 0; i < n; i++) if (!seen[i]) order[k++] = i;

        for (int i : order) {
            rethrow(mobs[i], errors[i]);
            if (!mobs[i].isRemoved()) ((Mover) mobs[i]).latticeFlushDeferred();
        }

        // Debug block-intersection subscribers write to the level from checkInsideBlocks: keep it serial then.
        boolean probe = !level.getServer().debugSubscribers().hasAnySubscriberFor(
            net.minecraft.util.debug.DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS);
        if (probe) {
            int[] probed = new int[n];
            parallel(n, level.getGameTime() + 1, i -> probed[i] = ((Mover) mobs[i]).latticeDeferredProbe(), mobs, errors);
            for (int i = 0; i < n; i++) {
                if ((probed[i] & 1) != 0) blocksProbed++;
                if ((probed[i] & 2) != 0) pushProbed++;
            }
        }

        for (int i : order) {
            rethrow(mobs[i], errors[i]);
            if (!mobs[i].isRemoved()) ((Mover) mobs[i]).latticeDeferredTail();
        }
        phaseNanos += System.nanoTime() - t0;
    }

    /** Runs {@code body} for every non-removed index on all cores (batches claimed in {@link #batchOrder}). */
    private static void parallel(int n, long tick, java.util.function.IntConsumer body, LivingEntity[] mobs, Throwable[] errors) {
        int batches = (n + BATCH - 1) / BATCH;
        int[] order = batchOrder(batches, tick);
        AtomicInteger next = new AtomicInteger();
        Runnable worker = () -> {
            for (int b; (b = next.getAndIncrement()) < batches; ) {
                int start = order[b] * BATCH, end = Math.min(n, start + BATCH);
                for (int i = start; i < end; i++) {
                    if (errors[i] != null || mobs[i].isRemoved()) continue;
                    try {
                        body.accept(i);
                    } catch (Throwable t) {
                        errors[i] = t;
                    }
                }
            }
        };

        phaseMain = Thread.currentThread();
        phaseActive = true;
        try {
            int helpers = Math.min(CORES, batches) - 1;
            if (helpers <= 0) {
                worker.run();
            } else {
                List<Future<?>> futures = new ArrayList<>(helpers);
                for (int i = 0; i < helpers; i++) futures.add(pool().submit(worker));
                worker.run();
                for (Future<?> f : futures) f.get();
            }
        } catch (Exception e) {
            throw new IllegalStateException("Lattice parallel mob phase failed", e);
        } finally {
            phaseActive = false;
            phaseMain = null;
        }
    }

    private static void rethrow(LivingEntity mob, Throwable error) {
        if (error != null) {
            CrashReport report = CrashReport.forThrowable(error, "Ticking entity (Lattice parallel movement)");
            CrashReportCategory category = report.addCategory("Entity being ticked");
            mob.fillCrashReportCategory(category);
            throw new ReportedException(report);
        }
    }

    private static int[] batchOrder(int batches, long tick) {
        int[] order = new int[batches];
        for (int i = 0; i < batches; i++) order[i] = i;
        if (SHUFFLE != 0L) {
            java.util.Random r = new java.util.Random(SHUFFLE ^ tick);
            for (int i = batches - 1; i > 0; i--) {
                int j = r.nextInt(i + 1), t = order[i];
                order[i] = order[j];
                order[j] = t;
            }
        }
        return order;
    }

    private static synchronized ExecutorService pool() {
        if (pool == null) {
            AtomicInteger id = new AtomicInteger();
            pool = Executors.newFixedThreadPool(CORES - 1, r -> new Worker(r, "Lattice Mob Worker #" + id.incrementAndGet()));
        }
        return pool;
    }

    private static final class Worker extends Thread {
        Worker(Runnable r, String name) {
            super(r, name);
            setDaemon(true);
        }
    }

    /** One line for gates: mob count, mobs suffocating in a block (must be 0), mobs on the ground. */
    public static String sanity(ServerLevel level) {
        int mobs = 0, stuck = 0, grounded = 0;
        for (Entity e : level.getAllEntities()) {
            if (!(e instanceof LivingEntity) || e instanceof Player) continue;
            mobs++;
            if (e.isInWall()) stuck++;
            if (e.onGround()) grounded++;
        }
        return String.format(java.util.Locale.ROOT, "[Lattice] sanity mobs=%d stuck=%d grounded=%d parallelMobs=%b mobCores=%d deferred=%d travelMs=%.1f phaseMs=%.1f blocksProbed=%d pushProbed=%d",
            mobs, stuck, grounded, ENABLED, CORES, deferredTotal, travelNanos / 1e6, phaseNanos / 1e6, blocksProbed, pushProbed)
            + "\n[Lattice] deferredByClass " + BY_CLASS.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue()[1] + "/" + e.getValue()[0]).collect(java.util.stream.Collectors.joining(" "));
    }
}
