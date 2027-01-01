package io.github.mainulf.lattice.mod;

/** One execution of a mod command. */
public interface CommandInvocation {
    /** Display name of whoever ran the command ("Server" for the console). */
    String sender();

    /** True if a player ran it. */
    boolean isPlayer();

    /** Everything after the command name, trimmed; empty if none. */
    String args();

    /** Send a line of feedback to the sender. */
    void reply(String message);

    ServerInfo server();
}
