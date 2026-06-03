package io.github.mainulf.lattice.worldgen;

/**
 * Worldgen noise kernel contract (§4). Maps flat coordinate inputs to a density field.
 *
 * <p>{@link PerlinNoise} is the scalar reference implementation — both the oracle that
 * defines correct output and the fallback when no accelerated kernel is available.
 * Accelerated variants (Vector API, native/GPU) must match it within the tolerance the
 * fenced determinism zone allows; they are selected at runtime by {@link NoiseKernelProvider}.
 */
public interface NoiseKernel {

    /** Sample density at a single point. All implementations must satisfy this contract. */
    float sample(float x, float y, float z);

    /**
     * Fill {@code out[0..count-1]} with density samples for the given coordinate arrays.
     * Arrays must all have length >= count. Default: scalar loop over {@link #sample}.
     * Accelerated implementations override this for throughput.
     */
    default void fill(int count, float[] x, float[] y, float[] z, float[] out) {
        for (int i = 0; i < count; i++) out[i] = sample(x[i], y[i], z[i]);
    }
}
