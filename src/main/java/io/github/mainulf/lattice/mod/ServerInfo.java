package io.github.mainulf.lattice.mod;

import java.util.List;

/**
 * A read-only, MC-free view of the running Lattice server for lifecycle hooks and commands.
 * Values describe the last completed Lattice tick.
 */
public interface ServerInfo {
    /** Ticks Lattice has run since start. */
    long tick();

    /** Number of regions (parallel scheduling units). */
    int regions();

    /** Worker threads available to each region's phase scheduler. */
    int schedulerCores();

    /** Entities the ECS currently tracks (owned items plus mirrored entities). */
    int ecsEntities();

    /** Wall time of the last regional step (all regions' systems), in nanoseconds. */
    long lastStepNanos();

    /** Loaded mod ids, in init order. */
    List<String> mods();
}
