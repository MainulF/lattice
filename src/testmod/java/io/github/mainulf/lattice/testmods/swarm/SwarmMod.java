package io.github.mainulf.lattice.testmods.swarm;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.EntityKind;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.Position;
import io.github.mainulf.lattice.ecs.Velocity;
import io.github.mainulf.lattice.mod.LatticeMod;
import io.github.mainulf.lattice.mod.ModContext;

/**
 * Benchmark mod (M5): a deliberately expensive per-entity steering system — each mob scores
 * {@link #SAMPLES} candidate headings against a smooth field of its position and nudges its
 * velocity toward the best one. Stands in for the kind of per-entity work (pathing heuristics,
 * flocking, custom AI) a mod would want spread over cores. Pure function of the snapshot, so the
 * result is identical on any core count.
 */
public final class SwarmMod implements LatticeMod {
    static final int SAMPLES = Integer.getInteger("lattice.swarmSamples", 256);

    @Override
    public void init(ModContext ctx) {
        ctx.registerSystem("steer", () -> (view, commit) -> {
            for (long e : view.query(EntityKind.class, Position.class, Velocity.class)) {
                EntityKind k = view.get(e, EntityKind.class);
                if (!k.is(EntityKind.MOB)) continue;
                Position p = view.get(e, Position.class);
                double best = 0.0, bestScore = Double.NEGATIVE_INFINITY;
                for (int i = 0; i < SAMPLES; i++) {
                    double a = i * (2.0 * StrictMath.PI / SAMPLES);
                    double x = p.x() + 4.0 * StrictMath.cos(a), z = p.z() + 4.0 * StrictMath.sin(a);
                    double score = StrictMath.sin(x * 0.07) * StrictMath.cos(z * 0.05)
                        + 0.5 * StrictMath.sin((x + z) * 0.031) - 0.01 * StrictMath.sqrt(x * x + z * z);
                    if (score > bestScore) { bestScore = score; best = a; }
                }
                Velocity v = view.get(e, Velocity.class);
                commit.set(e, new Velocity(v.dx() + 0.004 * StrictMath.cos(best), v.dy(),
                    v.dz() + 0.004 * StrictMath.sin(best)));
            }
        }, Access.builder().reads(EntityKind.class).reads(Position.class).reads(Velocity.class)
            .writes(Velocity.class).build(), Phase.AI, 0);
    }
}
