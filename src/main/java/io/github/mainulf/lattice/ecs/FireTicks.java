package io.github.mainulf.lattice.ecs;

/**
 * Remaining fire ticks for an entity. Mirrors the vanilla {@code Entity.remainingFireTicks}
 * field owned by {@link FireSystem} when
 * {@link io.github.mainulf.lattice.LatticeServer#FIRE_CARVED} is set.
 *
 * <p>Value semantics:
 * <ul>
 *   <li>{@code <= 0} — entity is not on fire.
 *   <li>{@code > 0} — ticks of fire remaining; decremented by 1 each tick.
 * </ul>
 */
public record FireTicks(int value) implements Component {}
