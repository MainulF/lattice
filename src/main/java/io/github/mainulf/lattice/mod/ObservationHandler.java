package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.Commit;
import io.github.mainulf.lattice.ecs.View;

/**
 * Reacts to a §2.8 observation event with the frozen snapshot: it may read through {@code view}
 * and stage writes through {@code commit}, nothing more — no synchronous world mutation.
 */
@FunctionalInterface
public interface ObservationHandler<E> {
    void observe(View view, Commit commit, E event);
}
