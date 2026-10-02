package io.github.mainulf.lattice.mod

import io.github.mainulf.lattice.ecs.Access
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
}
