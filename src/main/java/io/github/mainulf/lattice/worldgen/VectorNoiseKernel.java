package io.github.mainulf.lattice.worldgen;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Vector API (JEP 529, incubating) accelerated Perlin noise kernel. Legal only in the
 * §4 fenced determinism zone — Vector API is not bit-identical to scalar and is forbidden
 * on the deterministic tick path (§1.5).
 *
 * <p>Vectorizes the fade polynomial and trilinear interpolation over
 * {@link FloatVector#SPECIES_PREFERRED} lanes. Permutation table lookups remain scalar
 * (gather on arbitrary int arrays is not efficiently supported by the Java Vector API).
 *
 * <p>Do not instantiate directly; use {@link NoiseKernelProvider#best()} so the
 * capability probe selects this class only when the incubating module is present.
 */
public final class VectorNoiseKernel implements NoiseKernel {

    public static final VectorNoiseKernel INSTANCE = new VectorNoiseKernel();
    private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;

    @Override
    public float sample(float x, float y, float z) {
        return PerlinNoise.INSTANCE.sample(x, y, z);
    }

    @Override
    public void fill(int count, float[] x, float[] y, float[] z, float[] out) {
        int n = SPECIES.length();
        int i = 0;
        for (; i <= count - n; i += n) {
            fillLanes(n, x, y, z, out, i);
        }
        // Tail: scalar
        for (; i < count; i++) {
            out[i] = PerlinNoise.INSTANCE.sample(x[i], y[i], z[i]);
        }
    }

    private static void fillLanes(int n, float[] x, float[] y, float[] z, float[] out, int off) {
        // Load this lane's coordinates
        float[] lx = new float[n], ly = new float[n], lz = new float[n];
        System.arraycopy(x, off, lx, 0, n);
        System.arraycopy(y, off, ly, 0, n);
        System.arraycopy(z, off, lz, 0, n);

        // Integer grid cell and fractional part (scalar — needs conditional for negative floor)
        int[]   ix = new int[n],   iy = new int[n],   iz = new int[n];
        float[] fx = new float[n], fy = new float[n], fz = new float[n];
        for (int k = 0; k < n; k++) {
            int flx = (int) Math.floor(lx[k]);
            int fly = (int) Math.floor(ly[k]);
            int flz = (int) Math.floor(lz[k]);
            ix[k] = flx & 255;
            iy[k] = fly & 255;
            iz[k] = flz & 255;
            fx[k] = lx[k] - flx;
            fy[k] = ly[k] - fly;
            fz[k] = lz[k] - flz;
        }

        // Fade polynomial — vectorized using FMA: t^3 * (t*(6t-15)+10)
        // FMA fuses multiply-add without intermediate rounding, so the Vector path
        // may differ from the scalar path by up to ~1 ulp — the tolerance gate (§4.3).
        FloatVector vfx = FloatVector.fromArray(SPECIES, fx, 0);
        FloatVector vfy = FloatVector.fromArray(SPECIES, fy, 0);
        FloatVector vfz = FloatVector.fromArray(SPECIES, fz, 0);

        FloatVector vu = fadeFma(vfx);
        FloatVector vv = fadeFma(vfy);
        FloatVector vw = fadeFma(vfz);

        float[] u = new float[n], v = new float[n], w = new float[n];
        vu.intoArray(u, 0);
        vv.intoArray(v, 0);
        vw.intoArray(w, 0);

        // Gradient lookups + trilinear interpolation (scalar per lane)
        int[] perm = PerlinNoise.PERM;
        for (int k = 0; k < n; k++) {
            int aaa = perm[perm[perm[ix[k]  ] + iy[k]  ] + iz[k]  ];
            int aba = perm[perm[perm[ix[k]  ] + iy[k]+1] + iz[k]  ];
            int aab = perm[perm[perm[ix[k]  ] + iy[k]  ] + iz[k]+1];
            int abb = perm[perm[perm[ix[k]  ] + iy[k]+1] + iz[k]+1];
            int baa = perm[perm[perm[ix[k]+1] + iy[k]  ] + iz[k]  ];
            int bba = perm[perm[perm[ix[k]+1] + iy[k]+1] + iz[k]  ];
            int bab = perm[perm[perm[ix[k]+1] + iy[k]  ] + iz[k]+1];
            int bbb = perm[perm[perm[ix[k]+1] + iy[k]+1] + iz[k]+1];

            float fxi = fx[k], fyi = fy[k], fzi = fz[k];
            float g0 = PerlinNoise.grad(aaa, fxi,   fyi,   fzi  );
            float g1 = PerlinNoise.grad(baa, fxi-1, fyi,   fzi  );
            float g2 = PerlinNoise.grad(aba, fxi,   fyi-1, fzi  );
            float g3 = PerlinNoise.grad(bba, fxi-1, fyi-1, fzi  );
            float g4 = PerlinNoise.grad(aab, fxi,   fyi,   fzi-1);
            float g5 = PerlinNoise.grad(bab, fxi-1, fyi,   fzi-1);
            float g6 = PerlinNoise.grad(abb, fxi,   fyi-1, fzi-1);
            float g7 = PerlinNoise.grad(bbb, fxi-1, fyi-1, fzi-1);

            // Trilinear interpolation using FMA-computed u/v/w
            float l0 = g0 + u[k] * (g1 - g0);
            float l1 = g2 + u[k] * (g3 - g2);
            float l2 = g4 + u[k] * (g5 - g4);
            float l3 = g6 + u[k] * (g7 - g6);
            float m0 = l0 + v[k] * (l1 - l0);
            float m1 = l2 + v[k] * (l3 - l2);
            out[off + k] = m0 + w[k] * (m1 - m0);
        }
    }

    // Vectorized fade: t^3 * (t*(6t-15)+10) using FMA for fused multiply-add.
    // step1 = fma(t, 6, -15) = 6t - 15
    // step2 = fma(t, step1, 10) = t*(6t-15) + 10
    // result = t^3 * step2
    private static FloatVector fadeFma(FloatVector vt) {
        FloatVector six   = FloatVector.broadcast(SPECIES,   6f);
        FloatVector neg15 = FloatVector.broadcast(SPECIES, -15f);
        FloatVector ten   = FloatVector.broadcast(SPECIES,  10f);
        FloatVector step1 = vt.lanewise(VectorOperators.FMA, six, neg15);
        FloatVector step2 = vt.lanewise(VectorOperators.FMA, step1, ten);
        FloatVector t2    = vt.mul(vt);
        FloatVector t3    = t2.mul(vt);
        return t3.mul(step2);
    }
}
