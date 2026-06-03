package io.github.mainulf.lattice.ecs;

/**
 * Arena-bounds collision for the Phase 7 PoC (Phase.COLLISION).
 *
 * <p>Runs after {@link MovementSystem} has committed post-movement positions. When
 * an entity is found outside the arena bounds its position is clamped to the boundary
 * and the out-of-bounds velocity component is reflected (elastic wall bounce).
 *
 * <p><b>Partition-invariant by construction (§1.6):</b> every entity is handled
 * independently against fixed world geometry — no entity reads another entity's state.
 * The result is therefore identical whether the entity set is in one region or split
 * across many, making this system safe for any multi-region decomposition without
 * requiring cross-region messaging.
 */
@SystemDef(phase = Phase.COLLISION, priority = 50)
public final class ArenaCollisionSystem implements LatticeSystem {

    static final double X_MIN = 0.0, X_MAX = 100.0;
    static final double Y_MIN = 0.0, Y_MAX = 200.0;
    static final double Z_MIN = 0.0, Z_MAX = 100.0;

    @SuppressWarnings("java:S1444")
    public static final Access ACCESS = Access.builder()
        .reads(Position.class, Velocity.class)
        .writes(Position.class, Velocity.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(Position.class, Velocity.class)) {
            Position pos = view.get(id, Position.class);
            Velocity vel = view.get(id, Velocity.class);

            double x  = pos.x(), y  = pos.y(), z  = pos.z();
            double vx = vel.dx(), vy = vel.dy(), vz = vel.dz();
            boolean changed = false;

            if (x < X_MIN) { x = X_MIN; if (vx < 0) vx = -vx; changed = true; }
            if (x > X_MAX) { x = X_MAX; if (vx > 0) vx = -vx; changed = true; }
            if (y < Y_MIN) { y = Y_MIN; if (vy < 0) vy = -vy; changed = true; }
            if (y > Y_MAX) { y = Y_MAX; if (vy > 0) vy = -vy; changed = true; }
            if (z < Z_MIN) { z = Z_MIN; if (vz < 0) vz = -vz; changed = true; }
            if (z > Z_MAX) { z = Z_MAX; if (vz > 0) vz = -vz; changed = true; }

            if (changed) {
                commit.set(id, new Position(x, y, z));
                commit.set(id, new Velocity(vx, vy, vz));
            }
        }
    }
}
