package io.github.mainulf.lattice.mod;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.LatticeSystem;
import io.github.mainulf.lattice.ecs.Phase;

import java.util.function.Supplier;

/**
 * A mod system registration: {@code factory} makes one instance per region scheduler.
 * {@code once} systems (observation handlers) are never split into entity chunks.
 */
public record ModSystemSpec(String id, String modId, Supplier<LatticeSystem> factory,
                            Access access, Phase phase, int priority, boolean once) {}
