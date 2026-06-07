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
 * </ul>
 *
 * <p>Lava takes priority: an entity in lava takes 4 HP regardless of fire-tick state (vanilla
 * never applies the fire-damage branch while in lava).</p>
 *
 * <p>Registered at {@link Phase#INPUT} (priority 0), running before {@link Phase#AI}
 * where {@link FireSystem} decrements fire ticks. No intra-phase conflict (§3.4).</p>
 */
@SystemDef(phase = Phase.INPUT, priority = 0)
public final class HealthSystem implements LatticeSystem {

    public static final Access ACCESS = Access.builder()
        .reads(FireTicks.class)
        .reads(FluidStatus.class)
        .reads(ItemHealth.class)
        .writes(ItemHealth.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(FireTicks.class, ItemHealth.class)) {
            FluidStatus fs = view.get(id, FluidStatus.class);
            if (fs != null && fs.kind() == FluidStatus.LAVA) {
                // Lava damage: 4 HP per tick (§2.7, mirrors vanilla lavaHurt()).
                ItemHealth h = view.get(id, ItemHealth.class);
                commit.set(id, new ItemHealth(h.value() - 4));
            } else {
                // Fire damage: 1 HP every 20 ticks (§2.6, mirrors vanilla baseTick fire check).
                FireTicks ft = view.get(id, FireTicks.class);
                if (ft.value() <= 0 || ft.value() % 20 != 0) continue;
                ItemHealth h = view.get(id, ItemHealth.class);
                commit.set(id, new ItemHealth(h.value() - 1));
            }
        }
    }
}
