package io.github.mainulf.lattice.ecs;

/**
 * Maximum stack size for an item entity's current item type ({@code ItemStack.getMaxStackSize()}
 * at seed time). Immutable for the entity's lifetime — items do not change type in place.
 */
public record MaxStackSize(int value) implements Component {}
