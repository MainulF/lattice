package io.github.mainulf.lattice.demomods;

import io.github.mainulf.lattice.ecs.*;

/**
 * Reference mod: item-entity air-fall physics.
 *
 * Demonstrates how a declared system is written as a mod using only the public
 * Lattice API ({@link Component}, {@link LatticeSystem}, {@link Access}, {@link View},
 * {@link Commit}, {@link Phase}, {@link SystemDef}). No engine internals required.
 *
 * Produces bit-identical output to the engine's {@link MovementSystem} — verified by
 * {@code DemoMovementSystemTest.demoMovementSystem_hashIdenticalToMovementSystem()}.
 *
 * Operation order (must match vanilla {@code ItemEntity.tick()} air-fall branch):
 * <ol>
 *   <li>Gravity: {@code vy -= 0.04}</li>
 *   <li>Move by post-gravity velocity</li>
 *   <li>Friction: {@code vx/vz *= 0.98f} (float precision), {@code vy *= 0.98}</li>
 * </ol>
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 50)
public final class DemoMovementSystem implements LatticeSystem {

    private static final double GRAVITY     = 0.04;
    private static final double FRICTION_Y  = 0.98;
    // float literal — matches vanilla's `float friction = 0.98F` passed to Vec3.multiply
    private static final float  FRICTION_XZ = 0.98F;

    public static final Access ACCESS = Access.builder()
        .reads(Position.class, Velocity.class)
        .writes(Position.class, Velocity.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(Position.class, Velocity.class)) {
            Position pos = view.get(id, Position.class);
            Velocity vel = view.get(id, Velocity.class);

            double vy = vel.dy() - GRAVITY;

            double nx = pos.x() + vel.dx();
            double ny = pos.y() + vy;
            double nz = pos.z() + vel.dz();

            double fx = vel.dx() * FRICTION_XZ;
            double fy = vy * FRICTION_Y;
            double fz = vel.dz() * FRICTION_XZ;

            commit.set(id, new Position(nx, ny, nz));
            commit.set(id, new Velocity(fx, fy, fz));
        }
    }
}
