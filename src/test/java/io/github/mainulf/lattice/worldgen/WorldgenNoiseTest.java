package io.github.mainulf.lattice.worldgen;

import io.github.mainulf.lattice.ecs.OffTickContext;
import org.junit.jupiter.api.Test;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WorldgenNoiseTest {

    // ── 1. Scalar oracle: determinism ─────────────────────────────────────────

    @Test
    void scalarOracle_bitIdenticalAcrossRepeatedCalls() {
        NoiseKernel kernel = NoiseKernelProvider.scalar();
        int count = 512;
        float[] x = coords(count, 0.17f), y = coords(count, 0.31f), z = coords(count, 0.07f);
        float[] out1 = new float[count], out2 = new float[count];
        kernel.fill(count, x, y, z, out1);
        kernel.fill(count, x, y, z, out2);
        assertArrayEquals(out1, out2, 0f,
            "scalar oracle must be bit-identical on repeated calls with same inputs");
    }

    // ── 2. Scalar oracle: fill() == repeated sample() ─────────────────────────

    @Test
    void scalarOracle_fill_matchesSampleLoop() {
        NoiseKernel kernel = NoiseKernelProvider.scalar();
        int count = 256;
        float[] x = coords(count, 0.13f), y = coords(count, 0.09f), z = coords(count, 0.21f);
        float[] batch = new float[count];
        kernel.fill(count, x, y, z, batch);
        for (int i = 0; i < count; i++) {
            assertEquals(kernel.sample(x[i], y[i], z[i]), batch[i], 0f,
                "fill()[" + i + "] must match sample() for the same coordinates");
        }
    }

    // ── 3. FFM off-tick context: Arena-backed noise pipeline ──────────────────

    @Test
    void offTickContext_arenaAllocatedSegment_storeAndRecoverNoiseSamples() throws Exception {
        int count = 64;
        float[] x = coords(count, 0.11f), y = coords(count, 0.19f), z = coords(count, 0.05f);
        NoiseKernel kernel = NoiseKernelProvider.scalar();

        try (OffTickContext ctx = OffTickContext.create(1)) {
            MemorySegment outSeg = ctx.arena().allocate((long) count * Float.BYTES);

            Future<?> f = ctx.executor().submit(() -> {
                float[] heap = new float[count];
                kernel.fill(count, x, y, z, heap);
                // Write scalar results into off-heap Arena segment
                for (int i = 0; i < count; i++) {
                    outSeg.setAtIndex(ValueLayout.JAVA_FLOAT, i, heap[i]);
                }
            });
            f.get();

            // Read back from off-heap and compare to direct scalar
            for (int i = 0; i < count; i++) {
                float fromSeg = outSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
                float direct  = kernel.sample(x[i], y[i], z[i]);
                assertEquals(direct, fromSeg, 0f,
                    "off-heap segment value must match direct scalar sample at i=" + i);
            }
        }
    }

    // ── 4. Capability probe: scalar always available ──────────────────────────

    @Test
    void noiseKernelProvider_scalarAlwaysReturnsConsistentOracle() {
        NoiseKernel a = NoiseKernelProvider.scalar();
        NoiseKernel b = NoiseKernelProvider.scalar();
        assertNotNull(a);
        // Both handles must compute the same result (they are the same singleton)
        assertEquals(a.sample(1.5f, 2.3f, -0.7f), b.sample(1.5f, 2.3f, -0.7f), 0f);
    }

    // ── 5. Vector API shim: tolerance gate vs scalar oracle ───────────────────

    @Test
    void vectorKernel_fill_withinToleranceOfScalarOracle() {
        assumeTrue(NoiseKernelProvider.isVectorAvailable(),
            "Skipped: jdk.incubator.vector not present (run with --add-modules jdk.incubator.vector)");

        NoiseKernel scalar = NoiseKernelProvider.scalar();
        NoiseKernel vector = NoiseKernelProvider.best();
        assertNotSame(scalar, vector, "best() must return a different kernel when Vector is available");

        int count = 256;
        float[] x = coords(count, 0.17f), y = coords(count, 0.31f), z = coords(count, 0.07f);
        float[] scalarOut = new float[count], vectorOut = new float[count];
        scalar.fill(count, x, y, z, scalarOut);
        vector.fill(count, x, y, z, vectorOut);

        float maxDiff = 0f;
        for (int i = 0; i < count; i++) {
            maxDiff = Math.max(maxDiff, Math.abs(scalarOut[i] - vectorOut[i]));
        }
        // FMA-vs-non-FMA may introduce up to ~1 ulp per multiply-add step; across
        // the full Perlin computation (fade polynomial + 7 lerps) the bound is 1e-4.
        assertTrue(maxDiff < 1e-4f,
            "Vector kernel max abs diff " + maxDiff + " exceeded tolerance 1e-4");
    }

    // ── 6. select(false) — fallback branch always returns scalar ─────────────

    @Test
    void noiseKernelProvider_select_false_alwaysReturnsScalar() {
        assertSame(PerlinNoise.INSTANCE, NoiseKernelProvider.select(false),
            "select(false) must return PerlinNoise.INSTANCE regardless of runtime Vector availability");
    }

    // ── 7. select(true) — accelerated branch returns a different kernel ───────

    @Test
    void noiseKernelProvider_select_true_returnsVectorKernel() {
        assumeTrue(NoiseKernelProvider.isVectorAvailable(),
            "Skipped: jdk.incubator.vector not present; select(true) fallback-excepts to scalar");
        assertNotSame(PerlinNoise.INSTANCE, NoiseKernelProvider.select(true),
            "select(true) must return VectorNoiseKernel when module is available");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static float[] coords(int count, float step) {
        float[] c = new float[count];
        for (int i = 0; i < count; i++) c[i] = i * step - count * step * 0.5f;
        return c;
    }
}
