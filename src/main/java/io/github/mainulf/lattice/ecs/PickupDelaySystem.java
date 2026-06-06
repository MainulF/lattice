package io.github.mainulf.lattice.ecs;

/**
 * Decrements {@link PickupDelay} by one each tick, mirroring the vanilla
 * {@code ItemEntity.tick()} guard:
 * <pre>if (pickupDelay &gt; 0 &amp;&amp; pickupDelay != 32767) { pickupDelay--; }</pre>
 *
 * <p>Invariants:
 * <ul>
 *   <li>Value {@code 0} is a floor — never decremented below zero.
 *   <li>{@link PickupDelay#INFINITE} (32767) is never decremented — item stays non-pickup-able.
 * </ul>
 *
 * <p>Registered at {@link Phase#AI} (priority 0) so the countdown resolves before
 * {@link Phase#MOVEMENT} systems run, matching vanilla tick order.
 */
@SystemDef(phase = Phase.AI, priority = 0)
public final class PickupDelaySystem implements LatticeSystem {

    public static final Access ACCESS = Access.builder()
        .reads(PickupDelay.class)
        .writes(PickupDelay.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(PickupDelay.class)) {
            int delay = view.get(id, PickupDelay.class).value();
            if (delay == 0 || delay == PickupDelay.INFINITE) continue;
            commit.set(id, new PickupDelay(delay - 1));
        }
    }
}
