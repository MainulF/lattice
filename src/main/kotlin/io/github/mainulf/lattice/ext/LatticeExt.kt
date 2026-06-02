package io.github.mainulf.lattice.ext

import io.github.mainulf.lattice.ecs.Access
import io.github.mainulf.lattice.ecs.Commit
import io.github.mainulf.lattice.ecs.Component
import io.github.mainulf.lattice.ecs.View

// ── View extensions ────────────────────────────────────────────────────────────

inline fun <reified C : Component> View.get(entity: Long): C? =
    get(entity, C::class.java)

inline fun <reified C : Component> View.has(entity: Long): Boolean =
    has(entity, C::class.java)

@JvmName("queryOne")
@Suppress("UNCHECKED_CAST")
inline fun <reified C : Component> View.query(): LongArray =
    query(C::class.java)

@JvmName("queryTwo")
@Suppress("UNCHECKED_CAST")
inline fun <reified C1 : Component, reified C2 : Component> View.query(): LongArray =
    query(C1::class.java, C2::class.java)

// ── Commit extensions ──────────────────────────────────────────────────────────

inline fun <reified C : Component> Commit.remove(entity: Long): Unit =
    remove(entity, C::class.java)

// ── Access DSL ────────────────────────────────────────────────────────────────

/** Reified reads for single component type. */
inline fun <reified C : Component> Access.Builder.reads(): Access.Builder =
    reads(C::class.java)

/** Reified writes for single component type. */
inline fun <reified C : Component> Access.Builder.writes(): Access.Builder =
    writes(C::class.java)

/**
 * DSL to build an Access declaration. Example:
 * ```kotlin
 * val ACCESS = access {
 *     reads<Position>()
 *     reads<Velocity>()
 *     writes<Position>()
 *     writes<Velocity>()
 * }
 * ```
 */
fun access(block: Access.Builder.() -> Unit): Access =
    Access.builder().apply(block).build()
