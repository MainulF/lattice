package io.github.mainulf.lattice.ecs;

/**
 * Live-server movement for item entities: gravity + floor collision + friction + bounce,
 * plus fluid movement (water/lava) when a {@link FluidStatus} component is present.
 *
 * <p>Replicates the exact operation sequence from {@code ItemEntity.tick()} including the
 * on-ground case. Block data is read from {@link View#blocks()} (a frozen
 * {@link BlockSource} captured on the global tick thread before {@code coordinator.tick()}).
 *
 * <p>Fluid branch (when {@link FluidStatus} component is WATER or LAVA): the fluid velocity
 * formula is applied instead of gravity, matching vanilla {@code setUnderwaterMovement()} /
 * {@code setUnderLavaMovement()}. {@link FluidStatus} is not declared in {@link #ACCESS}
 * reads because it is never written by an ECS system — it is read optionally via
 * {@link View#get} with a null guard. The position update and friction steps are shared with
 * the dry-land path.
 *
 * <ol>
 *   <li>Velocity modification: fluid formula (WATER/LAVA) or gravity (NONE/absent).</li>
 *   <li>Move: {@code pos += (vx, vy_modified, vz)} + floor collision.</li>
 *   <li>Friction: {@code vx/vz *= blockFriction * 0.98f} if on ground, else {@code 0.98f}.</li>
 * </ol>
 *
 * <p>Registered by {@link io.github.mainulf.lattice.LatticeServer} when
 * {@code MOVEMENT_CARVED=true}.
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 50)
public final class LiveMovementSystem implements LatticeSystem {

    private static final double GRAVITY           = 0.04;
    private static final double FRICTION_Y        = 0.98;
    private static final float  FRICTION_AIR      = 0.98F;   // vanilla float literal in ItemEntity
    private static final double FLUID_MULT_WATER  = 0.99;    // setUnderwaterMovement multiplier
    private static final double FLUID_MULT_LAVA   = 0.95;    // setUnderLavaMovement multiplier
    private static final double FLUID_BUOY_THRESH = 0.06;    // vy threshold for buoyancy boost
    private static final double FLUID_BUOY        = 5.0e-4;  // upward boost when vy < threshold

    public static final Access ACCESS = Access.builder()
        .reads(Position.class, Velocity.class, FluidStatus.class, ItemPhysics.class)
        .writes(Position.class, Velocity.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        BlockSource blocks = view.blocks();
        for (long id : view.query(Position.class, Velocity.class, ItemPhysics.class)) {
            if (view.get(id, ItemPhysics.class).vanilla()) continue;
            Position pos = view.get(id, Position.class);
            Velocity vel = view.get(id, Velocity.class);

            // Pre-move block column — used for surfaceHeight (determines landing).
            // Math.floor keeps ECS package MC-free (no Mth dependency).
            int blockX = (int) Math.floor(pos.x());
            int blockZ = (int) Math.floor(pos.z());

            // 1. Velocity modification: fluid formula (if present) or gravity.
            FluidStatus fluid = view.get(id, FluidStatus.class);
            int fluidKind = (fluid != null) ? fluid.kind() : FluidStatus.NONE;
            double vy;
            double vx = vel.dx();
            double vz = vel.dz();
            if (fluidKind == FluidStatus.WATER) {
                vy  = vel.dy() + (vel.dy() < FLUID_BUOY_THRESH ? FLUID_BUOY : 0.0);
                vx *= FLUID_MULT_WATER;
                vz *= FLUID_MULT_WATER;
            } else if (fluidKind == FluidStatus.LAVA) {
                vy  = vel.dy() + (vel.dy() < FLUID_BUOY_THRESH ? FLUID_BUOY : 0.0);
                vx *= FLUID_MULT_LAVA;
                vz *= FLUID_MULT_LAVA;
            } else {
                vy = vel.dy() - GRAVITY;
            }

            // 2. Move + floor collision
            double nx = pos.x() + vx;
            double ny = pos.y() + vy;
            double nz = pos.z() + vz;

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
            double fx = vx * horizFric;
            // Block.updateEntityMovementAfterFallOn zeroes vy via multiply(1,0,1) on the
            // pre-zero velocity (which is negative after gravity). IEEE 754: negative * 0 = -0.0.
            // Must use -0.0 here to produce bit-identical output to vanilla's VanillaStateHasher.
            double fy = onGround ? -0.0 : vy * FRICTION_Y;
            double fz = vz * horizFric;

            // Mirror Entity.move()'s position-update threshold (Entity.java ~line 735):
            //   setPos only if: movementLength > 1e-7 OR delta.lengthSqr() - movementLength < 1e-7
            // movement = actual displacement after collision (y clipped by floor).
            // delta    = requested displacement (includes uncollided vy).
            // When entity is already at the floor with tiny vx: movement=(vx,0,0),
            // movementLength=vx²≤1e-7, delta.y² large → condition FALSE → setPos skipped.
            // When landing (pos.y > floor): movement.y = floor-pos.y ≠ 0, movementLength is large → applied.
            double actualDy = ny - pos.y();
            double movSq = vx * vx + actualDy * actualDy + vz * vz;
            double deltaSq = vx * vx + vy * vy + vz * vz;
            if (movSq > 1.0e-7 || (deltaSq - movSq) < 1.0e-7) {
                commit.set(id, new Position(nx, ny, nz));
            }
            commit.set(id, new Velocity(fx, fy, fz));
        }
    }
}
