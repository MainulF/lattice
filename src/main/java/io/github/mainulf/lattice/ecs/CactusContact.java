package io.github.mainulf.lattice.ecs;

/**
 * Whether an item entity is currently inside a cactus block this tick (§2.9).
 *
 * <p>Mirrors the vanilla path where {@code CactusBlock.entityInside()} calls
 * {@code entity.hurt(damageSources().cactus(), 1.0F)}, which for an
 * {@link net.minecraft.world.entity.item.ItemEntity ItemEntity} reduces {@code health} by 1.
 *
 * <p>Like {@link FluidStatus}, this component is <b>synced from MC by the host</b> via the
 * block snapshot captured in {@code LatticeServer.syncFromMC} — no staging required. The host
 * checks the block at the entity's floor position; if it is cactus, {@code CactusContact(true)}
 * is set. {@code CactusContact(false)} is the default (entity not in cactus).
 *
 * <p>It is a declared read in {@link HealthSystem#ACCESS}. Because the {@code ChunkedView}
 * pre-filter requires every declared read to be present on every processed entity, the host
 * seeds {@code CactusContact(false)} on all carved items every tick (see
 * {@code LatticeServer.seedHealthOnce}) before overriding with {@code true} for those in contact.
 */
public record CactusContact(boolean value) implements Component {}
