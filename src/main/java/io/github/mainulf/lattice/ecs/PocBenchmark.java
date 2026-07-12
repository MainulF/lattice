package io.github.mainulf.lattice.ecs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Phase 7 PoC — the thesis demonstration in one run.
 *
 * <h2>What this measures</h2>
 * <p>The design thesis (§5) is two curves on one chart:
 * <ol>
 *   <li><b>MSPT vs core count</b> — honest speedup curve with the Amdahl ceiling (~2–4×
 *       on this dense scene, not linear). The serial floor is the deterministic
 *       {@code applyCommits} pass (§1.2); the parallel fraction is the entity fan-out.
 *   <li><b>World-state hash vs core count</b> — a <em>flat line</em>. Identical at every
 *       core count. This is the correctness proof: same seed + inputs → same world.
 * </ol>
 *
 * <h2>The new claim — partition-invariance (§1.6)</h2>
 * <p>Beyond core-count invariance, this benchmark also asserts:
 * <pre>hash(1 region, N entities) == hash(K regions, N/K entities each)</pre>
 * after the same number of ticks. This is the strongest form of the determinism contract:
 * world state is identical regardless of how the entity set is partitioned across regions.
 * Folia provides no such guarantee (no determinism claim). MCMT provides none (races).
 * Bevy provides no such guarantee (ambiguities). Lattice can draw both lines together
 * because every system in this pipeline is partition-invariant by construction.
 *
 * <h2>Scenario</h2>
 * <p>10,000 entities in a fixed-seed arena [0,100] × [0,200] × [0,100]:
 * <ul>
 *   <li>{@link AiWanderSystem} (Phase.AI) — per-entity RNG horizontal wander.
 *   <li>{@link MovementSystem} (Phase.MOVEMENT) — gravity + position integration.
 *   <li>{@link ArenaCollisionSystem} (Phase.COLLISION) — elastic wall bounce.
 * </ul>
 * Entities start on a 100×100 grid at y=100, fall under gravity, wander sideways,
 * and bounce off all six arena walls. The scripted input is the fixed seed + initial
 * layout; no external input stream is required.
 *
 * <p>Run via: {@code ./gradlew runPocBenchmark}
 */
public final class PocBenchmark {

    static final int  ENTITIES      = Integer.parseInt(System.getProperty("lattice.pocEntities", "10000"));
    private static final int  WARMUP_TICKS  = 200;
    private static final int  MEASURE_TICKS = 500;
    private static final int  TRIALS        = 3;
    private static final int  CHECK_TICKS   = 100;

    /**
     * Sweep configuration, reproducible from the command line so the §5 PoC sweep no longer
     * requires editing these fields and recompiling (the wider session-53 sweep was collected
     * that way — see HANDOFF.md).
     */
    private static final int[] CORE_COUNTS =
        parseIntList(System.getProperty("lattice.pocCoreCounts"), new int[]{1, 2, 4, 8});
    private static final int REGIONS =
        Integer.parseInt(System.getProperty("lattice.pocRegions", "4"));
    /** (coordinator A, scheduler B) pairs for the multi-region benchmark, "A:B,A:B,...". */
    private static final int[][] MULTI_REGION_CONFIGS = parsePairList(
        System.getProperty("lattice.pocMultiRegionConfigs"),
        new int[][]{{1, 1}, {4, 1}, {1, 4}, {4, 2}, {2, 4}});

    private PocBenchmark() {}

    public static void main(String[] args) {
        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println("Lattice Phase 7 PoC — Fixed-seed entity arena");
        System.out.printf("  Entities: %,d  |  Arena: [0,100]×[0,200]×[0,100]%n", ENTITIES);
        System.out.println("  Systems:  AiWanderSystem (AI)  +  MovementSystem (MOVEMENT)");
        System.out.println("            +  ArenaCollisionSystem (COLLISION)");
        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println();

        runPartitionInvarianceOracle();
        System.out.println();
        runSingleRegionBenchmark();
        System.out.println();
        runMultiRegionBenchmark();
        System.out.println();
        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println("THESIS SUMMARY");
        System.out.println("  Curve 1: MSPT vs core count — measured speedup (see table above).");
        System.out.println("  Curve 2: World-state hash vs core count — must be a flat line (✓ above).");
        System.out.println("  Bonus:   Partition-invariance — 1-region == N-region hash (✓ above).");
        System.out.println();
        System.out.println("  Folia: no determinism claim.  MCMT: data races.  Bevy: ambiguities.");
        System.out.println("  Lattice draws both curves together. That is the whole thesis.");
        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println();
        System.out.println("CSV output:");
        System.out.println("  " + Path.of("build/poc-singleregion.csv").toAbsolutePath());
        System.out.println("  " + Path.of("build/poc-multiregion.csv").toAbsolutePath());
    }

    // ── §1.6 partition-invariance oracle ────────────────────────────────────────

    private static void runPartitionInvarianceOracle() {
        System.out.println("─── §1.6 Partition-Invariance Oracle ───────────────────────────────");
        System.out.println();
        System.out.printf(
            "  Claim: hash(1 region, %,d entities) == hash(%d regions, %,d each)%n",
            ENTITIES, REGIONS, ENTITIES / REGIONS);
        System.out.printf("  after %d ticks. Fails if any system reads a neighbour's state.%n%n",
            CHECK_TICKS);

        // Single-region run (serial, to isolate partition effect from concurrency effect)
        ComponentStore single = buildStoreForRegion(0, ENTITIES);
        try (PhaseScheduler s = newScheduler(single, 1)) {
            for (int t = 0; t < CHECK_TICKS; t++) s.tick();
        }
        long hashSingle = WorldStateHasher.hash(single, Position.class, Velocity.class);

        // Multi-region run (serial coordinator and schedulers — same isolation)
        int epr = ENTITIES / REGIONS;
        ComponentStore[] multi = buildMultiStores(REGIONS, epr);
        try (RegionCoordinator coord = buildCoordinator(multi, REGIONS, 1, 1)) {
            for (int t = 0; t < CHECK_TICKS; t++) coord.tick();
        }
        long hashMulti = WorldStateHasher.hash(List.of(multi), Position.class, Velocity.class);

        String verdict = (hashSingle == hashMulti) ? "PASS ✓" : "FAIL ✗";
        System.out.printf("  Single region:        %016x%n", hashSingle);
        System.out.printf("  %d regions (combined): %016x%n", REGIONS, hashMulti);
        System.out.printf("  Partition-invariance: %s%n", verdict);
        if (hashSingle != hashMulti) {
            System.out.println("  ERROR: a system is reading a neighbour — §1.6 violated.");
        }
    }

    // ── B-axis single-region benchmark ──────────────────────────────────────────

    private static void runSingleRegionBenchmark() {
        System.out.println("─── Single-Region Benchmark (B-axis, 10 k entities, full pipeline) ──");
        System.out.println();

        // Flat-line check: same hash at 1/2/4/8 cores.
        System.out.print("  Verifying world-state-hash flat line (1/2/4/8 cores)... ");
        DeterminismHarness.Scenario scene = new DeterminismHarness.Scenario() {
            @Override public ComponentStore buildStore() {
                return buildStoreForRegion(0, ENTITIES);
            }
            @Override public void registerSystems(PhaseScheduler s) { registerAll(s); }
            @Override public int ticks() { return 50; }
            @Override public List<Class<? extends Component>> hashedComponents() {
                return List.of(Position.class, Velocity.class);
            }
        };
        boolean flat;
        try {
            DeterminismHarness.replay(scene).at(1).at(2).at(4).at(8)
                .assertWorldStateHashIdenticalAcrossAllCoreCounts();
            flat = true;
            System.out.println("PASS — hash identical at 1/2/4/8 cores");
        } catch (AssertionError e) {
            flat = false;
            System.out.println("FAIL — " + e.getMessage());
        }
        System.out.println();

        System.out.printf("  %-8s  %-13s  %-12s  %-12s  %-8s  %s%n",
            "Cores", "MSPT (med)", "Compute ms", "Commit ms", "Speedup", "Hash");
        System.out.println("  " + "-".repeat(76));

        double baseline = Double.NaN;
        long   refHash  = 0L;

        List<String> csvRows = new ArrayList<>();
        csvRows.add("entities,cores,mspt_ms,compute_ms,commit_ms,speedup,hash");

        for (int cores : CORE_COUNTS) {
            double[] mspts     = new double[TRIALS];
            double[] computeMs = new double[TRIALS];
            double[] commitMs  = new double[TRIALS];

            for (int trial = 0; trial < TRIALS; trial++) {
                ComponentStore ws = buildStoreForRegion(0, ENTITIES);
                try (PhaseScheduler s = newScheduler(ws, cores)) {
                    for (int t = 0; t < WARMUP_TICKS; t++) s.tick();
                }
                ComponentStore ms = buildStoreForRegion(0, ENTITIES);
                long sumCN = 0, sumCommN = 0;
                try (PhaseScheduler s = newScheduler(ms, cores)) {
                    long t0 = System.nanoTime();
                    for (int t = 0; t < MEASURE_TICKS; t++) {
                        s.tick();
                        sumCN    += s.lastTickComputeNs();
                        sumCommN += s.lastTickCommitNs();
                    }
                    mspts[trial]     = (System.nanoTime() - t0) / 1_000_000.0 / MEASURE_TICKS;
                    computeMs[trial] = sumCN    / 1_000_000.0 / MEASURE_TICKS;
                    commitMs[trial]  = sumCommN / 1_000_000.0 / MEASURE_TICKS;
                }
            }

            ComponentStore hs = buildStoreForRegion(0, ENTITIES);
            try (PhaseScheduler s = newScheduler(hs, cores)) {
                for (int t = 0; t < MEASURE_TICKS; t++) s.tick();
            }
            long finalHash = WorldStateHasher.hash(hs, Position.class, Velocity.class);

            Arrays.sort(mspts); Arrays.sort(computeMs); Arrays.sort(commitMs);
            double median  = mspts[TRIALS / 2];
            double compute = computeMs[TRIALS / 2];
            double commit  = commitMs[TRIALS / 2];

            if (cores == 1) { baseline = median; refHash = finalHash; }
            double speedup  = baseline / median;
            String hashMark = flat && (finalHash == refHash) ? "✓" : "✗ DIVERGED";

            System.out.printf("  %-8d  %-13.4f  %-12.4f  %-12.4f  %-8.2fx  %016x %s%n",
                cores, median, compute, commit, speedup, finalHash, hashMark);

            csvRows.add(String.format("%d,%d,%.6f,%.6f,%.6f,%.6f,%016x",
                ENTITIES, cores, median, compute, commit, speedup, finalHash));
        }
        System.out.println();
        System.out.println("  Compute = entity fan-out (parallel). Commit = applyCommits (serial §1.2).");
        System.out.printf("  Serial fraction ≈ Commit / (Compute + Commit). " +
            "Amdahl ceiling ≈ 1 / serial_fraction.%n");

        Path csvPath = Path.of("build/poc-singleregion.csv");
        writeCsv(csvPath, csvRows);
    }

    // ── A+B multi-region benchmark ──────────────────────────────────────────────

    private static void runMultiRegionBenchmark() {
        int epr = ENTITIES / REGIONS;
        System.out.printf(
            "─── Multi-Region A+B Benchmark (%d regions × %,d entities) ────────────%n%n",
            REGIONS, epr);

        System.out.print("  Verifying A+B composed determinism... ");
        int[][] cfgs       = MULTI_REGION_CONFIGS;
        long[]  cfgHashes  = new long[cfgs.length];
        for (int ci = 0; ci < cfgs.length; ci++) {
            ComponentStore[] stores = buildMultiStores(REGIONS, epr);
            try (RegionCoordinator coord = buildCoordinator(stores, REGIONS, cfgs[ci][0], cfgs[ci][1])) {
                for (int t = 0; t < 50; t++) coord.tick();
            }
            cfgHashes[ci] = WorldStateHasher.hash(List.of(stores), Position.class, Velocity.class);
        }
        boolean flat = true;
        for (int ci = 1; ci < cfgs.length; ci++) {
            if (cfgHashes[ci] != cfgHashes[0]) { flat = false; break; }
        }
        System.out.println(flat ? "PASS — hash identical at all (A,B) configs"
                                : "FAIL — determinism violation");
        System.out.println();

        System.out.printf("  %-8s  %-8s  %-6s  %-13s  %-8s  %s%n",
            "Coord A", "Sched B", "A×B", "MSPT (med)", "Speedup", "Hash");
        System.out.println("  " + "-".repeat(66));

        double baseline = Double.NaN;
        long   refHash  = 0L;

        List<String> csvRows = new ArrayList<>();
        csvRows.add("entities,coordA,schedB,axb,mspt_ms,speedup,hash");

        for (int[] cfg : cfgs) {
            int A = cfg[0], B = cfg[1];
            double[] mspts = new double[TRIALS];

            for (int trial = 0; trial < TRIALS; trial++) {
                ComponentStore[] ws = buildMultiStores(REGIONS, epr);
                try (RegionCoordinator wc = buildCoordinator(ws, REGIONS, A, B)) {
                    for (int t = 0; t < WARMUP_TICKS; t++) wc.tick();
                }
                ComponentStore[] ms = buildMultiStores(REGIONS, epr);
                try (RegionCoordinator mc = buildCoordinator(ms, REGIONS, A, B)) {
                    long t0 = System.nanoTime();
                    for (int t = 0; t < MEASURE_TICKS; t++) mc.tick();
                    mspts[trial] = (System.nanoTime() - t0) / 1_000_000.0 / MEASURE_TICKS;
                }
            }

            ComponentStore[] hs = buildMultiStores(REGIONS, epr);
            try (RegionCoordinator hc = buildCoordinator(hs, REGIONS, A, B)) {
                for (int t = 0; t < MEASURE_TICKS; t++) hc.tick();
            }
            long finalHash = WorldStateHasher.hash(List.of(hs), Position.class, Velocity.class);

            Arrays.sort(mspts);
            double median = mspts[TRIALS / 2];
            if (A == 1 && B == 1) { baseline = median; refHash = finalHash; }

            double speedup  = baseline / median;
            String hashMark = flat && (finalHash == refHash) ? "✓" : "✗ DIVERGED";

            System.out.printf("  %-8d  %-8d  %-6s  %-13.4f  %-8.2fx  %016x %s%n",
                A, B, A + "×" + B + "=" + (A * B), median, speedup, finalHash, hashMark);

            csvRows.add(String.format("%d,%d,%d,%d,%.6f,%.6f,%016x",
                ENTITIES, A, B, A * B, median, speedup, finalHash));
        }
        System.out.println();
        System.out.println("  A = coordinator parallelism (axis A, Folia model).");
        System.out.println("  B = per-region entity fan-out (axis B, Bevy model).");
        System.out.println("  A×B = total compute concurrency. Serial floor = per-region applyCommits.");

        Path csvPath = Path.of("build/poc-multiregion.csv");
        writeCsv(csvPath, csvRows);
    }

    // ── Sweep config parsing ──────────────────────────────────────────────────────

    /** Parses "1,2,4,8" into {1,2,4,8}; returns {@code fallback} if {@code prop} is null/blank. */
    private static int[] parseIntList(String prop, int[] fallback) {
        if (prop == null || prop.isBlank()) return fallback;
        String[] parts = prop.split(",");
        int[] result = new int[parts.length];
        for (int i = 0; i < parts.length; i++) result[i] = Integer.parseInt(parts[i].trim());
        return result;
    }

    /** Parses "1:1,4:1,2:4" into {{1,1},{4,1},{2,4}}; returns {@code fallback} if null/blank. */
    private static int[][] parsePairList(String prop, int[][] fallback) {
        if (prop == null || prop.isBlank()) return fallback;
        String[] parts = prop.split(",");
        int[][] result = new int[parts.length][2];
        for (int i = 0; i < parts.length; i++) {
            String[] ab = parts[i].trim().split(":");
            result[i][0] = Integer.parseInt(ab[0].trim());
            result[i][1] = Integer.parseInt(ab[1].trim());
        }
        return result;
    }

    // ── CSV helper ──────────────────────────────────────────────────────────────

    private static void writeCsv(Path path, List<String> rows) {
        try {
            Files.createDirectories(path.getParent());
            Files.write(path, rows);
        } catch (IOException e) {
            System.err.println("  WARNING: could not write CSV to " + path + ": " + e.getMessage());
        }
    }

    // ── Helpers (package-private for tests) ─────────────────────────────────────

    /**
     * Build a single ComponentStore for region {@code regionIndex}, with
     * {@code entitiesPerRegion} entities. Entity IDs start at
     * {@code regionIndex * entitiesPerRegion + 1}.
     *
     * <p>Positions are on a deterministic 100×100 grid at y=100:
     * {@code x = ((id-1) % 100) + 0.5}, {@code z = ((id-1)/100 % 100) + 0.5}.
     * Identical formula in both single-region and multi-region setups → partition-invariant
     * initial conditions.
     */
    static ComponentStore buildStoreForRegion(int regionIndex, int entitiesPerRegion) {
        ComponentStore store = new ComponentStore();
        long start = (long) regionIndex * entitiesPerRegion + 1;
        for (long id = start; id < start + entitiesPerRegion; id++) {
            store.spawn(id, initialPosition(id), new Velocity(0.0, 0.0, 0.0));
        }
        return store;
    }

    /** Build {@code regions} stores, each pre-populated with {@code epr} entities. */
    static ComponentStore[] buildMultiStores(int regions, int epr) {
        ComponentStore[] stores = new ComponentStore[regions];
        for (int ri = 0; ri < regions; ri++) {
            stores[ri] = buildStoreForRegion(ri, epr);
        }
        return stores;
    }

    /** Register all three PoC systems on {@code sched}. */
    static void registerAll(PhaseScheduler sched) {
        sched.register("ai-wander",       new AiWanderSystem(),       AiWanderSystem.ACCESS,       Phase.AI,        50);
        sched.register("movement",        new MovementSystem(),        MovementSystem.ACCESS,        Phase.MOVEMENT,  50);
        sched.register("arena-collision", new ArenaCollisionSystem(), ArenaCollisionSystem.ACCESS, Phase.COLLISION, 50);
    }

    /** Create a PhaseScheduler wired with all three systems at the given parallelism. */
    static PhaseScheduler newScheduler(ComponentStore store, int cores) {
        PhaseScheduler s = new PhaseScheduler(store);
        s.setParallelism(cores);
        registerAll(s);
        return s;
    }

    /**
     * Build a RegionCoordinator over {@code stores} with coordinator parallelism {@code A}
     * and per-region scheduler parallelism {@code B}.
     */
    static RegionCoordinator buildCoordinator(ComponentStore[] stores, int regions, int A, int B) {
        RegionCoordinator coord = new RegionCoordinator();
        coord.setParallelism(A);
        for (int ri = 0; ri < regions; ri++) {
            PhaseScheduler sched = new PhaseScheduler(stores[ri]);
            sched.setParallelism(B);
            registerAll(sched);
            coord.addRegion(new Region(ri, stores[ri], sched));
        }
        return coord;
    }

    // Deterministic grid layout: 100-wide × 100-deep, all starting at y=100.
    private static Position initialPosition(long id) {
        long i = id - 1;
        return new Position((i % 100) + 0.5, 100.0, ((i / 100) % 100) + 0.5);
    }
}
