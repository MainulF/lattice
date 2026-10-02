package io.github.mainulf.lattice.ecs;

/**
 * One effect of a resolved water tick, for the host to apply through vanilla (§2.5 water
 * carve). {@link FluidTickResolver} emits these in the exact order vanilla's
 * {@code FlowingFluid.tick} would perform the corresponding calls, so applying them through
 * the real vanilla methods reproduces vanilla's neighbour updates and the re-entrant
 * {@code scheduleTick} calls they trigger — including the level's {@code subTickOrder}
 * counter — in vanilla order.
 *
 * @param kind        {@link #SET}, {@link #SCHEDULE}, {@link #SPREAD} or {@link #VANILLA_TICK}
 * @param stateId     SET: the new block state; SPREAD: the legacy block of the target fluid
 * @param fluidTypeId SCHEDULE: the fluid to schedule; SPREAD/VANILLA_TICK: the ticking fluid
 * @param direction   SPREAD only: the spread direction as a 3D data value (DOWN=0 … EAST=5)
 * @param delay       SCHEDULE only: tick delay
 */
public record FluidOp(int kind, int x, int y, int z, int stateId, int fluidTypeId, int direction, int delay) {

    /** {@code level.setBlock(pos, stateId, UPDATE_ALL)}. */
    public static final int SET = 0;
    /** {@code level.scheduleTick(pos, fluidTypeId, delay)}. */
    public static final int SCHEDULE = 1;
    /** {@code FlowingFluid.spreadTo(level, pos, level.getBlockState(pos), direction, target)}. */
    public static final int SPREAD = 2;
    /**
     * Hand this tick back to vanilla's own {@code ServerLevel.tickFluid} — emitted for every
     * entry of a component the resolver cannot model exactly (see {@link FluidProps}).
     */
    public static final int VANILLA_TICK = 3;

    static FluidOp set(int x, int y, int z, int stateId) {
        return new FluidOp(SET, x, y, z, stateId, -1, -1, 0);
    }

    static FluidOp schedule(int x, int y, int z, int fluidTypeId, int delay) {
        return new FluidOp(SCHEDULE, x, y, z, -1, fluidTypeId, -1, delay);
    }

    static FluidOp spread(int x, int y, int z, int direction, int stateId, int fluidTypeId) {
        return new FluidOp(SPREAD, x, y, z, stateId, fluidTypeId, direction, 0);
    }

    static FluidOp vanillaTick(int x, int y, int z, int fluidTypeId) {
        return new FluidOp(VANILLA_TICK, x, y, z, -1, fluidTypeId, -1, 0);
    }
}
