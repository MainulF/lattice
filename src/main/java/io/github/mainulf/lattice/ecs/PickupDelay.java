package io.github.mainulf.lattice.ecs;

/**
 * Pickup delay countdown for an item entity. Mirrors the vanilla {@code ItemEntity.pickupDelay}
 * field owned by {@link PickupDelaySystem} when
 * {@link io.github.mainulf.lattice.LatticeServer#PICKUP_CARVED} is set.
 *
 * <p>Value semantics:
 * <ul>
 *   <li>{@code 0} — item can be picked up immediately.
 *   <li>{@code 1..32766} — ticks remaining until pickup is allowed.
 *   <li>{@code 32767} ({@link #INFINITE}) — item can never be picked up.
 * </ul>
 */
public record PickupDelay(int value) implements Component {

    /** Sentinel: item can never be picked up. Matches vanilla {@code ItemEntity.pickupDelay == 32767}. */
    public static final int INFINITE = 32767;
}
