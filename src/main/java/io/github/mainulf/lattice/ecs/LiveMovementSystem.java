package io.github.mainulf.lattice.ecs;

/**
 * Live-server movement for item entities: gravity + floor collision + friction + bounce.
 *
 * <p>Replicates the exact operation sequence from {@code ItemEntity.tick()} including the
 * on-ground case. Block data is read from {@link View#blocks()} (a frozen
 * {@link BlockSource} captured on the global tick thread before {@code coordinator.tick()})
 * rather than from ECS components — this is the genuine §2.1 Layer-2 cleanse: the engine
 * owns the block snapshot and systems read it directly, with no pre-flattening step in
 * {@code syncFromMC} and no {@code FloorY}/{@code BlockFriction} components.
 *
 * <ol>
 *   <li>Gravity: {@code vy -= 0.04}</li>
 *   <li>Move: {@code pos += (vx, vy_post_gravity, vz)} + floor collision via
 *       {@code view.blocks().surfaceHeight(x, z)}</li>
 *   <li>Friction: {@code vx/vz *= blockFriction * 0.98f} if on ground, else {@code 0.98f};
 *       {@code vy = 0} if on ground (mirrors {@code Block.updateEntityMovementAfterFallOn}
 *       which zeroes vy for all normal blocks before ItemEntity applies friction)</li>
 * </ol>
 *
 * <p>Registered by {@link io.github.mainulf.lattice.LatticeServer} when
 * {@code MOVEMENT_CARVED=true}.
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 50)
public final class LiveMovementSystem implements LatticeSystem {

    private static final double GRAVITY      = 0.04;
    private static final double FRICTION_Y   = 0.98;
    private static final float  FRICTION_AIR = 0.98F; // matches vanilla: float literal in ItemEntity

    public static final Access ACCESS = Access.builder()
        .reads(Position.class, Velocity.class)
        .writes(Position.class, Velocity.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        BlockSource blocks = view.blocks();
        for (long id : view.query(Position.class, Velocity.class)) {
            Position pos = view.get(id, Position.class);
            Velocity vel = view.get(id, Velocity.class);

            // Pre-move block column — used for surfaceHeight (determines landing).
            // Math.floor keeps ECS package MC-free (no Mth dependency).
            int blockX = (int) Math.floor(pos.x());
            int blockZ = (int) Math.floor(pos.z());

            // 1. Gravity
            double vy = vel.dy() - GRAVITY;

            // 2. Move + floor collision
            double nx = pos.x() + vel.dx();
            double ny = pos.y() + vy;
            double nz = pos.z() + vel.dz();

            int floorY = blocks.surfaceHeight(blockX, blockZ);
            boolean onGround = false;
            if (ny < floorY) {
                ny = floorY;      // clip to floor surface
                onGround = true;
            }

            // 3. Friction: block friction when on ground, 0.98f in air.
            // Post-move block column for friction matches vanilla: getBlockPosBelowThatAffectsMyMovement()
            // uses this.position.x (post-move) not the pre-move position.
            float horizFric;
            if (onGround) {
                int fricX = (int) Math.floor(nx);
                int fricZ = (int) Math.floor(nz);
                // Block below entity: offset = 0.500001 matches vanilla carved path.
                int belowY = (int) Math.floor(pos.y() - 0.500001);
                float blockFriction = blocks.frictionBelow(fricX, belowY, fricZ);
                horizFric = blockFriction * 0.98f;
            } else {
                horizFric = FRICTION_AIR;
            }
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
