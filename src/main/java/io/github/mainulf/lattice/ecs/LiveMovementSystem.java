package io.github.mainulf.lattice.ecs;

/**
 * Live-server movement for item entities: gravity + floor collision + friction + bounce.
 *
 * <p>Replicates the exact operation sequence from {@code ItemEntity.tick()} including the
 * on-ground case, using synced {@link FloorY} and {@link BlockFriction} components for
 * block-state reads (§1.2 minimal path — no live {@code Level} access inside the system).
 *
 * <ol>
 *   <li>Gravity: {@code vy -= 0.04}</li>
 *   <li>Move: {@code pos += (vx, vy_post_gravity, vz)} + floor collision via {@link FloorY}</li>
 *   <li>Friction: {@code vx/vz *= blockFriction * 0.98f} if on ground, else {@code 0.98f};
 *       {@code vy = 0} if on ground (mirrors {@code Block.updateEntityMovementAfterFallOn}
 *       which zeroes vy for all normal blocks before ItemEntity applies friction)</li>
 * </ol>
 *
 * <p>Registered by {@link io.github.mainulf.lattice.LatticeServer} when
 * {@code MOVEMENT_CARVED=true}. Requires {@link FloorY} and {@link BlockFriction} to be
 * synced via {@code syncFromMC} before each tick.
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 50)
public final class LiveMovementSystem implements LatticeSystem {

    private static final double GRAVITY      = 0.04;
    private static final double FRICTION_Y   = 0.98;
    private static final float  FRICTION_AIR = 0.98F; // matches vanilla: float literal in ItemEntity

    public static final Access ACCESS = Access.builder()
        .reads(Position.class, Velocity.class, FloorY.class, BlockFriction.class)
        .writes(Position.class, Velocity.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(Position.class, Velocity.class, FloorY.class, BlockFriction.class)) {
            Position     pos      = view.get(id, Position.class);
            Velocity     vel      = view.get(id, Velocity.class);
            FloorY       floorY   = view.get(id, FloorY.class);
            BlockFriction bfric   = view.get(id, BlockFriction.class);

            // 1. Gravity
            double vy = vel.dy() - GRAVITY;

            // 2. Move + floor collision
            double nx = pos.x() + vel.dx();
            double ny = pos.y() + vy;
            double nz = pos.z() + vel.dz();

            boolean onGround = false;
            if (floorY != null && ny < floorY.value()) {
                ny = floorY.value();   // clip to floor surface
                onGround = true;       // vy unchanged — vanilla keeps it negative then bounces
            }

            // 3. Friction: block friction when on ground, 0.98f in air
            float horizFric = onGround && bfric != null
                ? bfric.value() * 0.98f
                : FRICTION_AIR;
            double fx = vel.dx() * horizFric;
            // Block.updateEntityMovementAfterFallOn (called by Entity.move on vertical collision)
            // zeroes vy for all normal blocks. The -0.5 bounce in ItemEntity.tick() is dead code
            // for non-slime/bed blocks — vy is already 0 by the time the bounce condition runs.
            double fy = onGround ? 0.0 : vy * FRICTION_Y;
            double fz = vel.dz() * horizFric;

            commit.set(id, new Position(nx, ny, nz));
            commit.set(id, new Velocity(fx, fy, fz));
        }
    }
}
