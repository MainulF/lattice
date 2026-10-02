package io.github.mainulf.lattice.ecs;

/**
 * A water scheduled tick Lattice owns outright (§2.5 sub-track D, fluids): staged by the host
 * from the {@code ServerLevel.fluidTicks.schedule} patch (vanilla's own {@code LevelTicks}
 * never receives it under {@code -Dlattice.fluidCarved}), drained by {@link FluidTickResolver}.
 *
 * <p>{@code triggerTick} and {@code seq} are copied verbatim from the {@code ScheduledTick}
 * vanilla built for the call ({@code gameTime + delay} and the level's global sub-tick counter),
 * and {@code priority} is the {@code TickPriority} value, so the drain order
 * {@code (triggerTick, priority, seq)} is vanilla's own {@code ScheduledTick.DRAIN_ORDER}.
 *
 * @param fluidTypeId opaque fluid registry ID (water source vs flowing water are distinct
 *                    types, and vanilla dedups per {@code (pos, type)}, not per position)
 */
public record PendingFluidTick(int x, int y, int z, int fluidTypeId, long triggerTick, int priority, long seq) {}
