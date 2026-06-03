package io.github.mainulf.lattice.ecs;

/** Heat accumulator written by BlockFxSystem; marks an entity as a block-heat receiver. */
public record HeatLevel(int value) implements Component {}
