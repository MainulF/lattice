package io.github.mainulf.lattice.mod

import io.github.mainulf.lattice.ecs.Access
import io.github.mainulf.lattice.ecs.BlockUpdatePartitioner
import io.github.mainulf.lattice.ecs.LatticeSystem
import io.github.mainulf.lattice.ecs.Phase
import java.util.function.Supplier

/**
 * A mod's entrypoint (§3). Named by `entrypoint=` in the jar's `lattice.mod.properties`; needs a
 * public no-arg constructor (or be a Kotlin `object`). [init] runs once, on the global thread,
 * before the first tick, in dependency order (ties by mod id) — never in jar discovery order.
 */
interface LatticeMod {
    fun init(ctx: ModContext)
}

/**
 * What a mod may do during [LatticeMod.init]. Every call after init returns throws: the loader
 * freezes the context once all mods are initialised (§2.7).
 */
interface ModContext {
    /** This mod's id; registered names are namespaced as `modId:name`. */
    val modId: String

    /**
     * Register a system. [factory] is called once per region — each region's scheduler owns its
     * own instance, so systems may keep per-instance state without sharing it across regions.
     * The RNG stream and same-priority tie-break key on the namespaced id, so they are stable
     * across load orders and mod sets.
     */
    fun registerSystem(name: String, factory: Supplier<LatticeSystem>, access: Access, phase: Phase, priority: Int)

    /** As above, reading phase/priority from `@SystemDef` and access from the static `ACCESS`. */
    fun registerSystem(name: String, factory: Supplier<LatticeSystem>)

    /**
     * §2.8 decision event: [handler] transforms the value whenever any system calls
     * [EventBus.decide] for [event]. Handlers run in (priority, mod id, subscription order) —
     * independent of load order.
     */
    fun <C, T> onDecision(event: DecisionEvent<C, T>, priority: Int, handler: DecisionHandler<C, T>)

    /**
     * §2.8 observation event: every inbox payload of [type] (sent with `commit.message`) is
     * handed to [handler] in [phase], once per region per tick — never once per entity chunk —
     * in the payloads' natural order, so delivery order does not depend on which region sent
     * them. [access] declares what the handler reads and writes, like a system.
     */
    fun <E : Comparable<E>> onObservation(name: String, type: Class<E>, access: Access, phase: Phase,
                                          priority: Int, handler: ObservationHandler<E>)

    /** The decision bus, for publishing from this mod's systems at tick time (frozen after init). */
    val events: EventBus

    /**
     * §2.5(b) redstone wall: split each BLOCK_FX cascade batch into independent networks that may
     * run in parallel. The engine checks every update lands in exactly one partition; it cannot
     * check that partitions are truly independent — that is the mod's contract. At most one mod
     * may install a partitioner.
     */
    fun setBlockUpdatePartitioner(partitioner: BlockUpdatePartitioner)

    /**
     * Register the server command `/name [args...]` ([permission]: vanilla op level, 0 anyone …
     * 4 owner). Command names are global — two mods, or a mod and a vanilla command, claiming
     * one name is a startup error. The handler runs on the server thread between ticks.
     */
    fun registerCommand(name: String, permission: Int, handler: CommandHandler)

    /** Run once when the server has finished starting (worlds loaded, before the first tick). */
    fun onServerStarted(handler: LifecycleHandler)

    /** Run once when the server begins shutting down. */
    fun onServerStopping(handler: LifecycleHandler)

    /**
     * Run after every Lattice tick on the global thread, after all regions committed — for
     * metrics, logging and scheduling. World changes belong in systems, not here.
     */
    fun onTickEnd(handler: LifecycleHandler)
}
