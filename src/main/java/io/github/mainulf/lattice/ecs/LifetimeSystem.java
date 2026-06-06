package io.github.mainulf.lattice.ecs;

/**
 * Increments {@link Age} each tick; stages {@link Despawn} when age reaches the item lifetime
 * limit (6000 ticks, matching {@code ItemEntity.LIFETIME}).
 *
 * <p>Mirrors the vanilla guard: entities with {@code age == -32768} (INFINITE_LIFETIME) are
 * never incremented or despawned. Registered on every scheduler when
 * {@link io.github.mainulf.lattice.LatticeServer#AGE_CARVED} is set.
 *
 * <p>4b.0 ordering: runs after {@link LiveMovementSystem} (priority 50) so entity physics
 * resolve before lifetime expiry in the same tick.
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 100)
public final class LifetimeSystem implements LatticeSystem {

    static final int LIFETIME          = 6000;
    static final int INFINITE_LIFETIME = -32768;

    public static final Access ACCESS = Access.builder()
        .reads(Age.class)
        .writes(Age.class, Despawn.class)
        .build();

    @Override
    public void run(View view, Commit commit) {
        for (long id : view.query(Age.class)) {
            int age = view.get(id, Age.class).value();
            if (age == INFINITE_LIFETIME) continue;
            int next = age + 1;
            if (next >= LIFETIME) {
                commit.set(id, new Despawn());
            } else {
                commit.set(id, new Age(next));
            }
        }
    }
}
