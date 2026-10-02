package io.github.mainulf.lattice.ecs;

/**
 * Frozen, MC-free per-block-state property table for the §2.5 water carve
 * ({@link FluidTickResolver}). Built once at bootstrap by the host from vanilla's own
 * predicates ({@code LatticeFluidProps.build}), then read-only and freely shareable across
 * threads (§2.7: registries are deeply immutable after load).
 *
 * <p>Indexed by the opaque block-state ID of {@link BlockSource#blockStateId}. The resolver
 * never interprets an ID numerically — it only looks it up here.
 *
 * <p><b>Fluid codes.</b> A water fluid state is encoded as a small int: {@link #EMPTY} (no
 * fluid), {@link #SOURCE} (amount 8, not falling), or {@link #flowing(int, boolean)} (amount
 * 1..8, falling flag in bit 4). These are the only water fluid states vanilla's
 * {@code FlowingFluid.getNewLiquid} can produce.
 *
 * <p><b>Modelled states.</b> {@link #modelled(int)} is false for any state the resolver cannot
 * decide exactly from this table: a non-water fluid (lava), a {@code LiquidBlockContainer}
 * (waterlogged blocks), a collision shape that is neither {@code Shapes.block()} nor
 * {@code Shapes.empty()} by identity, or a block with a dynamic shape. Reading such a state
 * makes the resolver hand the whole connected component back to vanilla rather than guess.
 */
public final class FluidProps {

    /** No fluid. */
    public static final int EMPTY = 0;
    /** Water source: amount 8, not falling. */
    public static final int SOURCE = 9;
    private static final int FALLING_BIT = 16;
    /** Size of the fluid-code space ({@link #legacyStateId} index range). */
    public static final int CODE_SPACE = 32;

    /** Flowing water of {@code amount} (1..8), optionally falling. */
    public static int flowing(int amount, boolean falling) {
        return amount | (falling ? FALLING_BIT : 0);
    }

    public static int amount(int code)       { return code == SOURCE ? 8 : code & 15; }
    public static boolean isSource(int code) { return code == SOURCE; }
    public static boolean isFalling(int code) { return code != SOURCE && (code & FALLING_BIT) != 0; }

    private final int[] fluidCode;
    private final boolean[] modelled;
    private final boolean[] canHoldAnyFluid;
    private final boolean[] fullShape;
    private final boolean[] solid;
    private final boolean[] air;
    private final int[] legacyStateId;
    private final int waterTypeId;
    private final int flowingWaterTypeId;
    private final int tickDelay;
    private final int dropOff;
    private final int slopeFindDistance;

    /**
     * @param fluidCode         per state: the water fluid code, or {@link #EMPTY}
     * @param modelled          per state: see class javadoc
     * @param canHoldAnyFluid   per state: vanilla {@code FlowingFluid.canHoldAnyFluid}
     * @param fullShape         per state: collision shape {@code == Shapes.block()} (a modelled
     *                          state that is not full has {@code Shapes.empty()})
     * @param solid             per state: {@code BlockState.isSolid()}
     * @param air               per state: {@code BlockState.isAir()}
     * @param legacyStateId     per fluid code: {@code FluidState.createLegacyBlock()} state ID
     * @param waterTypeId       fluid registry ID of the water source fluid
     * @param flowingWaterTypeId fluid registry ID of flowing water
     * @param tickDelay         water's {@code getTickDelay} (also its spread delay)
     * @param dropOff           water's {@code getDropOff}
     * @param slopeFindDistance water's {@code getSlopeFindDistance}
     */
    public FluidProps(int[] fluidCode, boolean[] modelled, boolean[] canHoldAnyFluid,
                      boolean[] fullShape, boolean[] solid, boolean[] air, int[] legacyStateId,
                      int waterTypeId, int flowingWaterTypeId,
                      int tickDelay, int dropOff, int slopeFindDistance) {
        int n = fluidCode.length;
        if (modelled.length != n || canHoldAnyFluid.length != n || fullShape.length != n
                || solid.length != n || air.length != n) {
            throw new IllegalArgumentException("per-state arrays must share one length");
        }
        if (legacyStateId.length != CODE_SPACE) {
            throw new IllegalArgumentException("legacyStateId must cover the fluid-code space");
        }
        this.fluidCode = fluidCode.clone();
        this.modelled = modelled.clone();
        this.canHoldAnyFluid = canHoldAnyFluid.clone();
        this.fullShape = fullShape.clone();
        this.solid = solid.clone();
        this.air = air.clone();
        this.legacyStateId = legacyStateId.clone();
        this.waterTypeId = waterTypeId;
        this.flowingWaterTypeId = flowingWaterTypeId;
        this.tickDelay = tickDelay;
        this.dropOff = dropOff;
        this.slopeFindDistance = slopeFindDistance;
    }

    /** False for an out-of-range ID as well as for the unmodelled states in the class javadoc. */
    public boolean modelled(int stateId) {
        return stateId >= 0 && stateId < modelled.length && modelled[stateId];
    }

    public int fluidCode(int stateId)          { return fluidCode[stateId]; }
    public boolean canHoldAnyFluid(int stateId) { return canHoldAnyFluid[stateId]; }
    public boolean fullShape(int stateId)      { return fullShape[stateId]; }
    public boolean solid(int stateId)          { return solid[stateId]; }
    public boolean air(int stateId)            { return air[stateId]; }
    public int legacyStateId(int code)         { return legacyStateId[code]; }

    /** Fluid registry ID of a non-empty water code: source vs flowing are distinct types. */
    public int fluidTypeId(int code) { return code == SOURCE ? waterTypeId : flowingWaterTypeId; }
    public int waterTypeId()         { return waterTypeId; }
    public int flowingWaterTypeId()  { return flowingWaterTypeId; }
    public int tickDelay()           { return tickDelay; }
    public int dropOff()             { return dropOff; }
    public int slopeFindDistance()   { return slopeFindDistance; }
}
