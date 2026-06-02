package io.github.mainulf.lattice.examplemod

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.ext.*
import io.github.mainulf.lattice.math.cos
import io.github.mainulf.lattice.math.sin
import kotlin.math.PI

/**
 * Example Kotlin mod system: gravity + per-entity wander AI.
 *
 * Demonstrates the full Kotlin authoring surface:
 *   - access {} DSL with reified reads/writes
 *   - view.query<C1, C2>(), view.get<C>(id)
 *   - view.rng().forEntity(id) for split-invariant per-entity RNG (§1.4)
 *   - lattice.math.sin/cos — StrictMath wrappers, determinism-safe (§1.5)
 *   - commit.set() with Kotlin-constructed records
 *
 * Coroutines and kotlin.math.* are forbidden on the tick path — see KOTLIN_MODDING.md.
 */
@SystemDef(phase = Phase.MOVEMENT, priority = 50)
class KtPhysicsWanderSystem : LatticeSystem {

    companion object {
        @JvmField
        val ACCESS: Access = access {
            reads<Position>()
            reads<Velocity>()
            writes<Position>()
            writes<Velocity>()
        }

        private const val GRAVITY = 0.04
        private const val WANDER_SCALE = 0.002
        // Float literal widened to double — matches Java's implicit float→double promotion.
        private val FRICTION_XZ: Double = 0.98f.toDouble()
        private const val FRICTION_Y = 0.98
    }

    override fun run(view: View, commit: Commit) {
        for (id in view.query<Position, Velocity>()) {
            val pos = view.get<Position>(id)!!
            val vel = view.get<Velocity>(id)!!

            // Per-entity RNG: pure function of (worldSeed, tick, systemId, entityId).
            // Split-invariant: does not include regionId in the seed (§1.6, 4b.3).
            val rng = view.rng().forEntity(id)
            val angle = rng.random().nextDouble() * PI * 2.0
            val wander = rng.random().nextDouble() * WANDER_SCALE

            // Wander nudge + gravity + integrate
            val ndx = vel.dx + cos(angle) * wander  // lattice.math.cos (StrictMath)
            val nvy = vel.dy - GRAVITY
            val ndz = vel.dz + sin(angle) * wander  // lattice.math.sin (StrictMath)

            commit.set(id, Position(pos.x + ndx, pos.y + nvy, pos.z + ndz))
            commit.set(id, Velocity(ndx * FRICTION_XZ, nvy * FRICTION_Y, ndz * FRICTION_XZ))
        }
    }
}
