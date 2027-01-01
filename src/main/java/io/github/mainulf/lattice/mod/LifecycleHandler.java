package io.github.mainulf.lattice.mod;

/** A server lifecycle hook. Runs on the global tick thread, never concurrently with systems. */
@FunctionalInterface
public interface LifecycleHandler {
    void handle(ServerInfo server);
}
