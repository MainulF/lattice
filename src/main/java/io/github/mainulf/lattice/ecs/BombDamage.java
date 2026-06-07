package io.github.mainulf.lattice.ecs;

/**
 * Pending explosion (blast) damage for an item entity this tick (§2.8).
 *
 * <p>Mirrors the vanilla path where an {@code Explosion} calls
 * {@code entity.hurtServer(damageSources().explosion(...), blastDamage)}, which for an
 * {@link net.minecraft.world.entity.item.ItemEntity ItemEntity} reduces
 * {@code health} by {@code (int) blastDamage} (see {@code ItemEntity.hurtServer}: the item
 * is destroyed once {@code health <= 0}).
 *
 * <p>Like {@link FluidStatus}, this component is <b>synced from MC by the host</b> (an explosion
 * subsystem stages the blast damage an entity is subject to) and is <b>never written by an ECS
 * system</b>. It is a declared read in {@link HealthSystem#ACCESS}. Because the
 * {@code ChunkedView} pre-filter requires every declared read to be present on every processed
 * entity, the host seeds {@code BombDamage(0)} on all carved items (see
 * {@code LatticeServer.seedHealthOnce}) — the same seed-on-all treatment {@link FluidStatus}
 * receives. Items not caught in a blast therefore carry {@code BombDamage(0)}, a no-op.
 *
 * <p>{@code amount} is the integer blast damage to subtract from {@link ItemHealth}. A value of
 * {@code 0} is a no-op (kept representable so the host can stage a zeroed component without
 * special-casing). Explosion damage is applied <i>additively</i> alongside lava/fire damage in
 * the same tick, matching vanilla where each {@code hurtServer} call subtracts independently.
 */
public record BombDamage(int amount) implements Component {}
