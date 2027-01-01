package io.github.mainulf.lattice.mod;

/**
 * A command registered by a mod: {@code /name [args...]}. {@code permission} is the vanilla op
 * level: 0 anyone, 1 moderator, 2 gamemaster, 3 admin, 4 owner.
 */
public record ModCommand(String name, String modId, int permission, CommandHandler handler) {}
