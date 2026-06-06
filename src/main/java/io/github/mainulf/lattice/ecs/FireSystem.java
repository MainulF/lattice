package io.github.mainulf.lattice.ecs;

/**
 * Decrements {@link FireTicks} by one each tick, mirroring the vanilla
 * {@code Entity.baseTick()} fire-countdown:
 * <pre>if (remainingFireTicks &gt; 0) { remainingFireTicks--; }</pre>
 *
 * <p>Invariants:
 * <ul>
 *   <li>Value {@code <= 0} is a floor — never decremented further.
 *   <li>Fire immune entities are not registered with this system; their countdown
 *       is handled by vanilla's {@code clearFire()} path.
 * </ul>
 *
 * <p>Registered at {@link Phase#AI} (priority 1) after {@link PickupDelaySystem}
 * (priority 0), matching vanilla tick order.
 */
@SystemDef(phase = Phase.AI, priority = 1)
public final class FireSystem implements LatticeSystem {

    public static final Access ACCESS = Access.builder()
        .reads(FireTicks.class)
        .writes(FireTicks.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(FireTicks.class)) {
            int ticks = view.get(id, FireTicks.class).value();
            if (ticks <= 0) continue;
            commit.set(id, new FireTicks(ticks - 1));
        }
    }
}
