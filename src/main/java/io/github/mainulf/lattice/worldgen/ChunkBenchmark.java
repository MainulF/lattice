package io.github.mainulf.lattice.worldgen;

import io.github.mainulf.lattice.ecs.OffTickContext;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Future;

/**
 * Chunk-scale worldgen noise benchmark.
 *
 * <p>Each "chunk column" is 16 wide × 16 deep × 256 tall = 4,096 samples (we use the
 * horizontal slice of a real Minecraft chunk). Benchmarks three things:
 *
 * <ol>
 *   <li><b>Single-chunk latency</b> — how long does one chunk's noise fill take? This is
 *       the critical-path number: if this exceeds ~1ms the server stalls on worldgen.
 *   <li><b>OffTickContext throughput</b> — how many chunks/second can the off-tick pool
 *       generate at 1/2/4/N threads? This is the §4 scaling curve.
 *   <li><b>Determinism oracle</b> — same chunk coords → identical noise output, always.
 *       Verifies the scalar oracle satisfies §1.1 (core-count-invariant on a fixed binary).
 * </ol>
 *
 * <p>The Vector API shim ({@link VectorNoiseKernel}) is included when available, but its
 * numbers are informational only — it is NOT legal on the deterministic tick path (§1.5).
 *
 * <p>Run via: {@code ./gradlew runChunkBenchmark}
 */
public final class ChunkBenchmark {

    /** Minecraft chunk: 16 wide × 16 deep × 16 tall per section, 16 sections = 256 tall. */
    private static final int CHUNK_X    = 16;
    private static final int CHUNK_Z    = 16;
    private static final int CHUNK_Y    = 256;
    private static final int SAMPLES_PER_CHUNK = CHUNK_X * CHUNK_Y * CHUNK_Z; // 65,536

    /** Chunk grid for the throughput test. */
    private static final int BENCH_CHUNKS   = 256;   // 16×16 area
    private static final int WARMUP_CHUNKS  = 32;
    private static final int TRIALS         = 3;
    private static final int[] THREAD_COUNTS = {1, 2, 4, 8};

    private ChunkBenchmark() {}

    public static void main(String[] args) throws Exception {
        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println("Lattice Phase 5 — Chunk-scale worldgen noise benchmark");
        System.out.printf("  Chunk size: %d×%d×%d = %,d samples/chunk%n",
            CHUNK_X, CHUNK_Y, CHUNK_Z, SAMPLES_PER_CHUNK);
        System.out.printf("  Throughput test: %d chunks (%dx%d area)%n",
            BENCH_CHUNKS, (int) Math.sqrt(BENCH_CHUNKS), (int) Math.sqrt(BENCH_CHUNKS));
        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println();

        NoiseKernel scalar = NoiseKernelProvider.scalar();
        NoiseKernel best   = NoiseKernelProvider.best();
        boolean vectorAvailable = best != scalar;

        runDeterminismOracle(scalar);
        System.out.println();
        runSingleChunkLatency(scalar, best, vectorAvailable);
        System.out.println();
        runOffTickThroughput(scalar, vectorAvailable ? best : null);
        System.out.println();

        System.out.println("══════════════════════════════════════════════════════════════════════");
        System.out.println("KEY NUMBERS");
        System.out.println("  Chunk latency < 1ms = server can keep up with player movement.");
        System.out.println("  OffTickContext scales linearly = worldgen is not on the tick path.");
        System.out.println("  Flat determinism line = §1.1 holds for worldgen noise.");
        System.out.println("══════════════════════════════════════════════════════════════════════");
    }

    // ── 1. Determinism oracle ────────────────────────────────────────────────────

    private static void runDeterminismOracle(NoiseKernel scalar) {
        System.out.println("─── Determinism Oracle ─────────────────────────────────────────────");
        System.out.println();
        System.out.println("  Claim: same chunk coords → identical noise output (§1.1).");
        System.out.print("  Running 3 independent fills of chunk (0,0)... ");

        float[][] results = new float[3][];
        for (int run = 0; run < 3; run++) {
            float[] xs = new float[SAMPLES_PER_CHUNK];
            float[] ys = new float[SAMPLES_PER_CHUNK];
            float[] zs = new float[SAMPLES_PER_CHUNK];
            fillChunkCoords(0, 0, xs, ys, zs);
            float[] out = new float[SAMPLES_PER_CHUNK];
            scalar.fill(SAMPLES_PER_CHUNK, xs, ys, zs, out);
            results[run] = out;
        }

        boolean identical = true;
        for (int i = 0; i < SAMPLES_PER_CHUNK; i++) {
            if (results[0][i] != results[1][i] || results[1][i] != results[2][i]) {
                identical = false;
                break;
            }
        }
        System.out.println(identical ? "PASS ✓ — bit-identical across all runs" : "FAIL ✗ — diverged");

        System.out.print("  Verifying 16 distinct chunks produce distinct noise... ");
        long[] chunkHashes = new long[16];
        for (int cx = 0; cx < 4; cx++) {
            for (int cz = 0; cz < 4; cz++) {
                float[] xs = new float[SAMPLES_PER_CHUNK];
                float[] ys = new float[SAMPLES_PER_CHUNK];
                float[] zs = new float[SAMPLES_PER_CHUNK];
                fillChunkCoords(cx, cz, xs, ys, zs);
                float[] out = new float[SAMPLES_PER_CHUNK];
                scalar.fill(SAMPLES_PER_CHUNK, xs, ys, zs, out);
                chunkHashes[cx * 4 + cz] = floatArrayHash(out);
            }
        }
        long first = chunkHashes[0];
        boolean allSame = true;
        for (long h : chunkHashes) if (h != first) { allSame = false; break; }
        System.out.println(allSame ? "FAIL ✗ — all chunks identical (noise is constant)"
                                   : "PASS ✓ — chunks produce distinct outputs");
    }

    // ── 2. Single-chunk latency ──────────────────────────────────────────────────

    private static void runSingleChunkLatency(NoiseKernel scalar, NoiseKernel best,
                                               boolean vectorAvailable) {
        System.out.println("─── Single-Chunk Latency ───────────────────────────────────────────");
        System.out.println();
        System.out.printf("  One chunk fill: %,d samples. Warmup: %d fills.%n",
            SAMPLES_PER_CHUNK, WARMUP_CHUNKS);
        System.out.println();

        float[] xs = new float[SAMPLES_PER_CHUNK];
        float[] ys = new float[SAMPLES_PER_CHUNK];
        float[] zs = new float[SAMPLES_PER_CHUNK];
        fillChunkCoords(7, 7, xs, ys, zs);
        float[] out = new float[SAMPLES_PER_CHUNK];

        System.out.printf("  %-24s  %-12s  %-12s  %s%n",
            "Kernel", "Median (µs)", "Min (µs)", "Tick budget (50ms)");
        System.out.println("  " + "-".repeat(64));

        measureLatency("Scalar (oracle)", scalar, xs, ys, zs, out);
        if (vectorAvailable) {
            measureLatency("Vector API (FMA shim)", best, xs, ys, zs, out);
        } else {
            System.out.println("  Vector API shim: not available (--add-modules jdk.incubator.vector required)");
        }
    }

    private static void measureLatency(String name, NoiseKernel kernel,
                                        float[] xs, float[] ys, float[] zs, float[] out) {
        for (int i = 0; i < WARMUP_CHUNKS; i++) kernel.fill(SAMPLES_PER_CHUNK, xs, ys, zs, out);

        long[] usArr = new long[TRIALS * 10];
        for (int i = 0; i < usArr.length; i++) {
            long t0 = System.nanoTime();
            kernel.fill(SAMPLES_PER_CHUNK, xs, ys, zs, out);
            usArr[i] = (System.nanoTime() - t0) / 1000;
        }
        Arrays.sort(usArr);
        long median = usArr[usArr.length / 2];
        long min    = usArr[0];
        double budgetPct = median / 50_000.0 * 100.0;  // % of 50ms tick budget

        System.out.printf("  %-24s  %-12d  %-12d  %.1f%% of 50ms tick%n",
            name, median, min, budgetPct);
    }

    // ── 3. OffTickContext parallel throughput ────────────────────────────────────

    private static void runOffTickThroughput(NoiseKernel scalar, NoiseKernel vector)
            throws Exception {
        System.out.println("─── OffTickContext Parallel Throughput ─────────────────────────────");
        System.out.println();
        System.out.printf("  Generating %d chunks using OffTickContext thread pool.%n", BENCH_CHUNKS);
        System.out.printf("  Deterministic oracle (scalar) + optional Vector shim.%n%n");

        System.out.printf("  %-10s  %-14s  %-14s  %-8s  %s%n",
            "Threads", "Chunks/sec", "Msamples/sec", "Speedup", "Kernel");
        System.out.println("  " + "-".repeat(60));

        double baselineChunksPerSec = Double.NaN;

        for (int threads : THREAD_COUNTS) {
            double med = measureThroughput(scalar, threads, "Scalar");
            double chunksPerSec = BENCH_CHUNKS / (med / 1000.0);
            double msamplesPerSec = chunksPerSec * SAMPLES_PER_CHUNK / 1_000_000.0;

            if (threads == 1) baselineChunksPerSec = chunksPerSec;
            double speedup = chunksPerSec / baselineChunksPerSec;

            System.out.printf("  %-10d  %-14.1f  %-14.2f  %-8.2fx  Scalar%n",
                threads, chunksPerSec, msamplesPerSec, speedup);
        }

        if (vector != null) {
            System.out.println();
            baselineChunksPerSec = Double.NaN;
            for (int threads : THREAD_COUNTS) {
                double med = measureThroughput(vector, threads, "Vector");
                double chunksPerSec = BENCH_CHUNKS / (med / 1000.0);
                double msamplesPerSec = chunksPerSec * SAMPLES_PER_CHUNK / 1_000_000.0;

                if (threads == 1) baselineChunksPerSec = chunksPerSec;
                double speedup = chunksPerSec / baselineChunksPerSec;

                System.out.printf("  %-10d  %-14.1f  %-14.2f  %-8.2fx  Vector API%n",
                    threads, chunksPerSec, msamplesPerSec, speedup);
            }
        }
        System.out.println();
        System.out.println("  OffTickContext = §4 fenced zone; scaling here does NOT affect tick determinism.");
    }

    private static double measureThroughput(NoiseKernel kernel, int threads, String label)
            throws Exception {
        // Warmup
        try (OffTickContext ctx = OffTickContext.create(threads)) {
            submitChunkBatch(ctx, kernel, WARMUP_CHUNKS).forEach(f -> {
                try { f.get(); } catch (Exception e) { throw new RuntimeException(e); }
            });
        }

        double[] msArr = new double[TRIALS];
        for (int trial = 0; trial < TRIALS; trial++) {
            try (OffTickContext ctx = OffTickContext.create(threads)) {
                long t0 = System.nanoTime();
                submitChunkBatch(ctx, kernel, BENCH_CHUNKS).forEach(f -> {
                    try { f.get(); } catch (Exception e) { throw new RuntimeException(e); }
                });
                msArr[trial] = (System.nanoTime() - t0) / 1_000_000.0;
            }
        }
        Arrays.sort(msArr);
        return msArr[TRIALS / 2];
    }

    private static List<Future<?>> submitChunkBatch(OffTickContext ctx, NoiseKernel kernel,
                                                     int count) {
        List<Future<?>> futures = new ArrayList<>(count);
        int side = (int) Math.ceil(Math.sqrt(count));
        int submitted = 0;
        for (int cx = 0; submitted < count; cx++) {
            for (int cz = 0; cz < side && submitted < count; cz++, submitted++) {
                final int fcx = cx, fcz = cz;
                futures.add(ctx.executor().submit(() -> {
                    float[] xs = new float[SAMPLES_PER_CHUNK];
                    float[] ys = new float[SAMPLES_PER_CHUNK];
                    float[] zs = new float[SAMPLES_PER_CHUNK];
                    fillChunkCoords(fcx, fcz, xs, ys, zs);
                    float[] out = new float[SAMPLES_PER_CHUNK];
                    kernel.fill(SAMPLES_PER_CHUNK, xs, ys, zs, out);
                }));
            }
        }
        return futures;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────

    /** Populate coord arrays for the given chunk origin (cx*16, cz*16). */
    private static void fillChunkCoords(int cx, int cz, float[] xs, float[] ys, float[] zs) {
        int i = 0;
        for (int x = 0; x < CHUNK_X; x++) {
            for (int y = 0; y < CHUNK_Y; y++) {
                for (int z = 0; z < CHUNK_Z; z++) {
                    xs[i] = (cx * CHUNK_X + x) * 0.0625f;   // MC scale: 1/16 per block
                    ys[i] = y * 0.0625f;
                    zs[i] = (cz * CHUNK_Z + z) * 0.0625f;
                    i++;
                }
            }
        }
    }

    private static long floatArrayHash(float[] arr) {
        long h = 0xcbf29ce484222325L;
        for (float v : arr) {
            h ^= Float.floatToRawIntBits(v);
            h *= 0x00000100000001b3L;
        }
        return h;
    }
}
