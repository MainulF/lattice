package io.github.mainulf.lattice.ecs;

/**
 * A scheduled tick (block or fluid) Lattice owns outright (§2.5 sub-track D): staged by the host
 * from the {@code ServerLevel} {@code blockTicks}/{@code fluidTicks} {@code schedule} patch —
 * vanilla's own {@code LevelTicks} never receives it under the carve flag.
 *
 * <p>{@code triggerTick} and {@code seq} are copied verbatim from the {@code ScheduledTick}
 * vanilla built for the call ({@code gameTime + delay} and the level's global sub-tick counter),
 * and {@code priority} is the {@code TickPriority} value, so the drain order
 * {@code (triggerTick, priority, seq)} is vanilla's own {@code ScheduledTick.DRAIN_ORDER}.
 *
 * @param typeId opaque block or fluid registry ID (vanilla dedups per {@code (pos, type)})
 */
public record PendingTick(int x, int y, int z, int typeId, long triggerTick, int priority, long seq) {}
