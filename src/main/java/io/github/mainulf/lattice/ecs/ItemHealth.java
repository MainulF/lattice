package io.github.mainulf.lattice.ecs;

/**
 * Hit points remaining for an item entity. Mirrors the vanilla
 * {@code ItemEntity.health} field, owned by {@link HealthSystem} when
 * {@link io.github.mainulf.lattice.LatticeServer#HEALTH_CARVED} is set.
 *
 * <p>Value semantics:
 * <ul>
 *   <li>{@code > 0} — entity is alive.
 *   <li>{@code <= 0} — entity is destroyed; {@code applyToMC} calls {@code discard()}.
 * </ul>
 *
 * <p>Default value on spawn: 5 (matching vanilla {@code ItemEntity.health = 5}).
 */
public record ItemHealth(int value) implements Component {}
