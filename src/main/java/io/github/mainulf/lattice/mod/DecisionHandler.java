package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.View;

/**
 * Transforms a decision value (§2.8). Must be a pure function of its arguments: it may run on
 * any system thread, concurrently, and its result — not a side effect — is the only output.
 */
@FunctionalInterface
public interface DecisionHandler<C, T> {
    T decide(View view, C context, T value);
}
