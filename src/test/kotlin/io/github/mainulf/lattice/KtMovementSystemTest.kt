package io.github.mainulf.lattice

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.ext.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

// ── Kotlin MovementSystem twin ────────────────────────────────────────────────
//
// Replicates Java MovementSystem (Phase 1 air-fall scenario) using K2 API surface.
// Operation order must exactly match the Java twin:
//   1. Gravity: vy -= 0.04
//   2. Move by post-gravity velocity (no collision)
//   3. Friction: vx/vz *= 0.98f (float precision), vy *= 0.98 (double)
//
// FRICTION_XZ_D = 0.98f.toDouble() replicates Java's implicit float→double widening.
// Without this, 0.98 (double) != 0.9800000190734863 (float widened) → hash diverges.

@SystemDef(phase = Phase.MOVEMENT, priority = 50)
private class KtMovementSystem : LatticeSystem {

    companion object {
        @JvmField
        val ACCESS: Access = access {
            reads<Position>()
            reads<Velocity>()
            writes<Position>()
            writes<Velocity>()
        }

        private const val GRAVITY = 0.04
        private const val FRICTION_Y = 0.98
        // Float literal, widened to double — matches Java's `float FRICTION_XZ = 0.98F`
        private val FRICTION_XZ_D: Double = 0.98f.toDouble()
    }

    override fun run(view: View, commit: Commit) {
        for (id in view.query<Position, Velocity>()) {
            val pos = view.get<Position>(id)!!
            val vel = view.get<Velocity>(id)!!

            val vy = vel.dy - GRAVITY
            val nx = pos.x + vel.dx
            val ny = pos.y + vy
            val nz = pos.z + vel.dz
            val fx = vel.dx * FRICTION_XZ_D
            val fy = vy * FRICTION_Y
            val fz = vel.dz * FRICTION_XZ_D

            commit.set(id, Position(nx, ny, nz))
            commit.set(id, Velocity(fx, fy, fz))
        }
    }
}

// ── Gate tests ────────────────────────────────────────────────────────────────

class KtMovementSystemTest {

    // Guard: confirms ACCESS went through the declared path, not the opaque fallback.
    // The hash gate cannot distinguish declared from opaque — only this check can.
    @Test
    fun ktMovementSystem_accessIsNonOpaque() {
        assertFalse(KtMovementSystem.ACCESS.isOpaque)
    }

    // Guard: verifies that @JvmField on the companion hoists ACCESS to a public static
    // field that cls.getField("ACCESS") resolves. Without @JvmField, the scheduler's
    // reflection registration (PhaseScheduler.register(id, system)) silently falls back
    // to Access.OPAQUE — the exact failure the primary KOTLIN_MODDING.md path warns about.
    @Test
    fun ktMovementSystem_accessFieldFoundBySchedulerReflection() {
        val field = KtMovementSystem::class.java.getField("ACCESS")
        assertFalse((field.get(null) as io.github.mainulf.lattice.ecs.Access).isOpaque)
    }

    // K2 gate, part 1: Kotlin twin is deterministic — flat hash at 1/2/4 cores.
    @Test
    fun ktMovementSystem_flatHashAcrossCoreCounts() {
        DeterminismHarness.replay(object : DeterminismHarness.Scenario {
            override fun buildStore() = buildMovementStore(100)
            override fun registerSystems(scheduler: PhaseScheduler) {
                scheduler.register("MovementSystem", KtMovementSystem(),
                    KtMovementSystem.ACCESS, Phase.MOVEMENT, 50)
            }
            override fun ticks() = 50
            @Suppress("UNCHECKED_CAST")
            override fun hashedComponents() =
                listOf(Position::class.java, Velocity::class.java)
                    as List<Class<out Component>>
        }).at(1).at(2).at(4).assertWorldStateHashIdenticalAcrossAllCoreCounts()
    }

    // K2 gate, part 2: Kotlin twin hash == Java MovementSystem hash, tick-for-tick.
    // This is the cross-language equivalence proof — same system ID used in both runs
    // so RNG seeds (if any) are identical (MovementSystem draws no RNG, but rigour first).
    @Test
    fun ktMovementSystem_hashIdenticalToJavaTwin() {
        val javaHashes = runForHashes(100, 50) { scheduler ->
            scheduler.register("MovementSystem", MovementSystem(),
                MovementSystem.ACCESS, Phase.MOVEMENT, 50)
        }
        val kotlinHashes = runForHashes(100, 50) { scheduler ->
            scheduler.register("MovementSystem", KtMovementSystem(),
                KtMovementSystem.ACCESS, Phase.MOVEMENT, 50)
        }
        assertArrayEquals(javaHashes, kotlinHashes,
            "Kotlin twin hash diverged from Java twin — check float precision (0.98f vs 0.98)")
    }
}

// ── Helpers ───────────────────────────────────────────────────────────────────

private fun buildMovementStore(entities: Int): ComponentStore =
    ComponentStore().apply {
        for (id in 1L..entities.toLong()) {
            spawn(id, Position(id * 1.5, 100.0, id * 2.5), Velocity(0.0, 0.0, 0.0))
        }
    }

@Suppress("UNCHECKED_CAST")
private fun runForHashes(entities: Int, ticks: Int, register: (PhaseScheduler) -> Unit): LongArray {
    val store = buildMovementStore(entities)
    val log = LongArray(ticks)
    PhaseScheduler(store).use { scheduler ->
        register(scheduler)
        repeat(ticks) { t ->
            scheduler.tick()
            log[t] = WorldStateHasher.hash(store, Position::class.java, Velocity::class.java)
        }
    }
    return log
}
