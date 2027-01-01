package io.github.mainulf.lattice.mod;

/**
 * A mod command body. Runs on the server thread between ticks; returns the command's result
 * value (Brigadier convention: 1 = success, 0 = nothing done). Throwing reports the error to the
 * sender.
 */
@FunctionalInterface
public interface CommandHandler {
    int run(CommandInvocation invocation);
}
