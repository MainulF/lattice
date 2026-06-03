package io.github.mainulf.lattice.worldgen;

import java.util.Arrays;

/**
 * Phase 5 worldgen-noise throughput benchmark — scalar oracle vs. Vector API accelerated kernel.
 *
 * <p>Measures {@link NoiseKernel#fill fill()} throughput (Msamples/sec) at three batch sizes
 * to show how vectorization amortizes permutation-table overhead as batches grow. The scalar
 * oracle ({@link PerlinNoise}) is always included; the Vector API shim
 * ({@link VectorNoiseKernel}) runs when the {@code jdk.incubator.vector} module is present
 * (same probe used by {@link NoiseKernelProvider#best()}).
 *
 * <p>Tolerance gate is embedded before the timing loop: max abs diff between the Vector and
 * scalar outputs must be &lt; 1e-4 across all batch sizes (§4.3 contract). If the assertion
 * fails the benchmark prints a prominent warning but continues — timing still tells you the
 * implementation is fast, you just know the correctness contract is broken.
 *
 * <p>Run via: {@code ./gradlew runWorldgenBenchmark}
 */
public final class WorldgenBenchmark {

    /** Batch sizes to sweep. Smaller = more call-setup overhead; larger = better SIMD amortization. */
    private static final int[] BATCH_SIZES   = {64, 256, 1024, 4096};
    /** Fills per timing measurement (timed body = N × fill(batch, ...)). */
    private static final int   FILLS         = 30_000;
    private static final int   WARMUP_FILLS  = 5_000;
    private static final int   TRIALS        = 3;

    /** Determinism tolerance gate (§4.3): Vector FMA may diverge from scalar by at most this. */
    private static final float MAX_DIFF = 1e-4f;

    private WorldgenBenchmark() {}

    public static void main(String[] args) {
        System.out.printf("Lattice Phase 5 — worldgen noise throughput benchmark%n");
        System.out.printf("Scalar oracle: PerlinNoise (reference + fallback)%n");

        NoiseKernel best = NoiseKernelProvider.best();
        boolean vectorAvailable = best != PerlinNoise.INSTANCE;
        System.out.printf("Accelerated kernel: %s%n%n",
            vectorAvailable ? best.getClass().getSimpleName() : "(not available — module absent)");

        // ── Tolerance gate ────────────────────────────────────────────────────
        if (vectorAvailable) {
            System.out.print("Tolerance gate (Vector vs scalar, max abs diff < 1e-4)... ");
            float maxDiff = 0f;
            for (int batch : BATCH_SIZES) {
                float[] x = coords(batch, 0),  y = coords(batch, 1),  z = coords(batch, 2);
                float[] scalarOut = new float[batch], vectorOut = new float[batch];
                PerlinNoise.INSTANCE.fill(batch, x, y, z, scalarOut);
                best.fill(batch, x, y, z, vectorOut);
                for (int i = 0; i < batch; i++) {
                    float d = Math.abs(scalarOut[i] - vectorOut[i]);
                    if (d > maxDiff) maxDiff = d;
                }
            }
            if (maxDiff < MAX_DIFF) {
                System.out.printf("PASS (max diff = %.2e)%n%n", maxDiff);
            } else {
                System.out.printf("FAIL — max diff %.2e exceeds tolerance %.2e%n%n",
                    maxDiff, MAX_DIFF);
            }
        }

        // ── Throughput table ──────────────────────────────────────────────────
        System.out.printf("%-8s  %-8s  %-22s  %-22s  %s%n",
            "Kernel", "Batch", "Throughput (Msamples/s)", "Speedup vs scalar", "Notes");
        System.out.println("-".repeat(85));

        for (int batch : BATCH_SIZES) {
            double scalarMSps = measureFillThroughput(PerlinNoise.INSTANCE, batch);

            if (vectorAvailable) {
                double vectorMSps = measureFillThroughput(best, batch);
                double speedup = vectorMSps / scalarMSps;
                System.out.printf("%-8s  %-8d  %-22.1f  %-22s  %s%n",
                    "scalar", batch, scalarMSps, "1.00×", "oracle + fallback");
                System.out.printf("%-8s  %-8d  %-22.1f  %-22s  %s%n",
                    "vector", batch, vectorMSps,
                    String.format("%.2f×", speedup),
                    "FMA fade poly, scalar perm lookups");
            } else {
                System.out.printf("%-8s  %-8d  %-22.1f  %-22s  %s%n",
                    "scalar", batch, scalarMSps, "(vector absent)", "oracle + fallback");
            }
            System.out.println();
        }

        System.out.printf("Fills per trial: %,d | Warmup: %,d | Trials: %d (median)%n",
            FILLS, WARMUP_FILLS, TRIALS);
        System.out.printf("Vector API accelerates the fade polynomial (FMA); permutation%n" +
            "  lookups remain scalar (no efficient gather over int[] in Java Vector API).%n" +
            "  Speedup grows with batch because per-call setup overhead amortizes.%n%n" +
            "  VectorNoiseKernel is fenced in OffTickContext — NEVER on the deterministic%n" +
            "  tick path (§1.5: FMA is not bit-identical to scalar).%n");
    }

    // ── Measurement ──────────────────────────────────────────────────────────

    private static double measureFillThroughput(NoiseKernel kernel, int batch) {
        float[] x = coords(batch, 0), y = coords(batch, 1), z = coords(batch, 2);
        float[] out = new float[batch];

        // Warmup: drive JIT before timing.
        for (int f = 0; f < WARMUP_FILLS; f++) kernel.fill(batch, x, y, z, out);

        double[] msps = new double[TRIALS];
        for (int trial = 0; trial < TRIALS; trial++) {
            long t0 = System.nanoTime();
            for (int f = 0; f < FILLS; f++) kernel.fill(batch, x, y, z, out);
            long elapsed = System.nanoTime() - t0;
            // Msamples/s = (batch * FILLS) / elapsed_ns * 1e3
            msps[trial] = (double) batch * FILLS / elapsed * 1_000.0;
        }
        Arrays.sort(msps);
        return msps[TRIALS / 2];
    }

    // ── Coordinate helpers ────────────────────────────────────────────────────

    /** Build a float[] of length {@code n} with distinct non-integer coords seeded by {@code axis}. */
    private static float[] coords(int n, int axis) {
        float[] c = new float[n];
        for (int i = 0; i < n; i++) c[i] = (i * 0.37f) + (axis * 7.13f) + 0.5f;
        return c;
    }
}
