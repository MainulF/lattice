package io.github.mainulf.lattice.ecs;

/**
 * Per-entity wander AI (Phase.AI).
 *
 * <p>Applies a small random horizontal impulse to each entity's velocity each tick.
 * Uses a per-entity splittable RNG stream ({@link LatticeRng#forEntity}) so the
 * decision is deterministic and split-invariant: the stream's seed depends only on
 * {@code (worldSeed, tick, systemId, entityId)}, never on which region the entity
 * lives in (§1.4/§1.6).
 */
@SystemDef(phase = Phase.AI, priority = 50)
public final class AiWanderSystem implements LatticeSystem {

    private static final double WANDER = 0.002;

    @SuppressWarnings("java:S1444")
    public static final Access ACCESS = Access.builder()
        .reads(Velocity.class)
        .writes(Velocity.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(Velocity.class)) {
            Velocity vel = view.get(id, Velocity.class);
            LatticeRng rng = view.rng().forEntity(id);
            double dvx = (rng.random().nextDouble() * 2.0 - 1.0) * WANDER;
            double dvz = (rng.random().nextDouble() * 2.0 - 1.0) * WANDER;
            commit.set(id, new Velocity(vel.dx() + dvx, vel.dy(), vel.dz() + dvz));
        }
    }
}
