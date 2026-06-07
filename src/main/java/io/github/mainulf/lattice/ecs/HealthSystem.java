package io.github.mainulf.lattice.ecs;

/**
 * Applies health damage to item entities on the ECS tick path (§2.6–§2.7).
 *
 * <p>Two damage sources, matching vanilla {@code Entity} behaviour:</p>
 * <ul>
 *   <li><b>Lava damage (§2.7, 4 HP/tick):</b> when {@link FluidStatus#LAVA}. Mirrors vanilla
 *       {@code Entity.lavaHurt()} → {@code hurtServer(lava(), 4.0F)}, which fires via
 *       {@code applyEffectsFromBlocks()} every tick the entity is inside lava. In the carved path
 *       {@code applyEffectsFromBlocks()} is suppressed by the {@code !MOVEMENT_CARVED} guard, so
 *       this system provides the equivalent damage.</li>
 *   <li><b>Fire damage (§2.6, 1 HP every 20 ticks):</b> when {@code FireTicks > 0 && FireTicks % 20 == 0}
 *       and the entity is NOT in lava. Mirrors vanilla {@code Entity.baseTick()} fire-damage check.</li>
 *   <li><b>Explosion damage (§2.8, {@code (int) blastDamage} HP):</b> when an optional
 *       {@link BombDamage} component is present. Mirrors vanilla
 *       {@code ItemEntity.hurtServer(explosion, dmg)} → {@code health -= (int) dmg}. Applied
 *       <i>additively</i> on top of lava/fire damage in the same tick, matching vanilla where
 *       each {@code hurtServer} call subtracts independently.</li>
 * </ul>
 *
 * <p>Lava takes priority over fire: an entity in lava takes 4 HP regardless of fire-tick state
 * (vanilla never applies the fire-damage branch while in lava). Explosion damage is independent
 * of the fluid/fire branch and stacks with whichever of the two applies.</p>
 *
 * <p>{@link BombDamage} is a declared read in {@link #ACCESS}, synced from MC and never written
 * by an ECS system — exactly like {@link FluidStatus}. Because the {@code ChunkedView} pre-filter
 * requires every declared read to be present on every processed entity, the host seeds
 * {@code BombDamage(0)} on all carved items (see {@code LatticeServer.seedHealthOnce}); items not
 * caught in a blast carry {@code BombDamage(0)}, a no-op. The {@link View#get} call is still
 * null-guarded so the system is also correct in pure-ECS tests that omit the component.</p>
 *
 * <p>Registered at {@link Phase#INPUT} (priority 0), running before {@link Phase#AI}
 * where {@link FireSystem} decrements fire ticks. No intra-phase conflict (§3.4).</p>
 */
@SystemDef(phase = Phase.INPUT, priority = 0)
public final class HealthSystem implements LatticeSystem {

    public static final Access ACCESS = Access.builder()
        .reads(FireTicks.class)
        .reads(FluidStatus.class)
        .reads(BombDamage.class)
        .reads(CactusContact.class)
        .reads(ItemHealth.class)
        .writes(ItemHealth.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(FireTicks.class, ItemHealth.class)) {
            int damage = 0;

            // Fluid/fire damage: lava takes priority over fire (vanilla skips the fire-damage
            // branch while in lava).
            FluidStatus fs = view.get(id, FluidStatus.class);
            if (fs != null && fs.kind() == FluidStatus.LAVA) {
                // Lava damage: 4 HP per tick (§2.7, mirrors vanilla lavaHurt()).
                damage += 4;
            } else {
                // Fire damage: 1 HP every 20 ticks (§2.6, mirrors vanilla baseTick fire check).
                FireTicks ft = view.get(id, FireTicks.class);
                if (ft.value() > 0 && ft.value() % 20 == 0) damage += 1;
            }

            // Explosion damage: additive on top of lava/fire (§2.8).
            BombDamage bomb = view.get(id, BombDamage.class);
            if (bomb != null) damage += bomb.amount();

            // Cactus damage: 1 HP when inside a cactus block (§2.9, mirrors
            // CactusBlock.entityInside() → hurtServer(cactus, 1.0F)). Independent of
            // lava/fire/explosion — stacks additively. Declared read, seeded as
            // CactusContact(false) on all carved items; null-guarded for pure-ECS tests.
            CactusContact cactus = view.get(id, CactusContact.class);
            if (cactus != null && cactus.value()) damage += 1;

            if (damage > 0) {
                ItemHealth h = view.get(id, ItemHealth.class);
                commit.set(id, new ItemHealth(h.value() - damage));
            }
        }
    }
}
