package io.github.mainulf.lattice.worldgen;

/**
 * Runtime capability probe: selects the best available {@link NoiseKernel} (§4.3).
 * The scalar kernel is always available as oracle and fallback.
 *
 * <p>Vector API detection uses reflection so that {@link VectorNoiseKernel} is never
 * class-loaded when the incubating module is absent — avoiding a hard link that would
 * fail at startup without {@code --add-modules jdk.incubator.vector}.
 */
public final class NoiseKernelProvider {

    private static final boolean VECTOR_AVAILABLE;

    static {
        boolean v = false;
        try {
            Class.forName("jdk.incubator.vector.FloatVector");
            v = true;
        } catch (ClassNotFoundException | UnsupportedClassVersionError ignored) { }
        VECTOR_AVAILABLE = v;
    }

    /** Always returns the scalar oracle. Use for correctness checks and as the fallback. */
    public static NoiseKernel scalar() { return PerlinNoise.INSTANCE; }

    /**
     * Returns the best available kernel: Vector API accelerated when the incubating
     * module is present and loaded, scalar otherwise. The two kernels produce output
     * within the §4.3 fenced tolerance (max absolute difference < 1e-4 per sample).
     */
    public static NoiseKernel best() {
        return select(VECTOR_AVAILABLE);
    }

    /** True if the incubating Vector API module is present at runtime. */
    public static boolean isVectorAvailable() { return VECTOR_AVAILABLE; }

    /**
     * Package-private: select the kernel for a given availability flag. Extracted so
     * tests can exercise both the fallback (false) and accelerated (true) branches
     * without having to manipulate the JVM module graph.
     */
    static NoiseKernel select(boolean vectorAvailable) {
        if (!vectorAvailable) return PerlinNoise.INSTANCE;
        try {
            return (NoiseKernel) Class
                .forName("io.github.mainulf.lattice.worldgen.VectorNoiseKernel")
                .getField("INSTANCE")
                .get(null);
        } catch (Exception e) {
            return PerlinNoise.INSTANCE;
        }
    }

    private NoiseKernelProvider() {}
}
