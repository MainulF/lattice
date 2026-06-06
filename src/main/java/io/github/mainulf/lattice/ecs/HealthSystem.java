package io.github.mainulf.lattice.ecs;

/**
 * Applies fire damage to item entities on the ECS tick path (§2.6).
 *
 * <p>Mirrors vanilla {@code Entity.baseTick()} fire-damage condition:
 * <pre>if (remainingFireTicks &gt; 0 &amp;&amp; remainingFireTicks % 20 == 0 &amp;&amp; !isInLava()) hurtServer(1.0F);</pre>
 *
 * <p>Reads {@link FireTicks} from the pre-tick snapshot (all Phase.AI systems read the
 * same frozen store state, so the value here equals what vanilla would have checked before
 * {@link FireSystem} decrements it). Skips entities in lava ({@link FluidStatus#LAVA})
 * — vanilla only applies fire damage when not in lava.
 *
 * <p>Registered at {@link Phase#INPUT} (priority 0), which runs before {@link Phase#AI}
 * where {@link FireSystem} decrements the tick. Phase.INPUT sees the pre-tick
 * FireTicks value — identical to what vanilla checks — and there is no intra-phase
 * conflict with FireSystem (§3.4).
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
            FireTicks ft = view.get(id, FireTicks.class);
            if (ft.value() <= 0 || ft.value() % 20 != 0) continue;
            FluidStatus fs = view.get(id, FluidStatus.class);
            if (fs != null && fs.kind() == FluidStatus.LAVA) continue;
            ItemHealth h = view.get(id, ItemHealth.class);
            commit.set(id, new ItemHealth(h.value() - 1));
        }
    }
}
