package io.github.mainulf.lattice

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.examplemod.KtPhysicsWanderSystem
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * K3 gate: example Kotlin mod runs deterministically through the harness at 1/2/4 cores.
 * Exercises lattice.math.sin/cos (StrictMath wrappers) and per-entity RNG in parallel.
 */
class KtExampleModTest {

    @Test
    fun ktPhysicsWanderSystem_accessIsNonOpaque() {
        assertFalse(KtPhysicsWanderSystem.ACCESS.isOpaque)
    }

    // Verifies @JvmField hoists ACCESS to a public static field that the scheduler's
    // cls.getField("ACCESS") reflection path can find. This backs KOTLIN_MODDING.md's
    // primary recommendation (scheduler.register(id, system) with no explicit access arg).
    @Test
    fun ktPhysicsWanderSystem_accessFieldFoundBySchedulerReflection() {
        val field = KtPhysicsWanderSystem::class.java.getField("ACCESS")
        assertFalse((field.get(null) as io.github.mainulf.lattice.ecs.Access).isOpaque)
    }

    @Test
    fun ktPhysicsWanderSystem_flatHashAcrossCoreCounts() {
        DeterminismHarness.replay(object : DeterminismHarness.Scenario {
            override fun buildStore(): ComponentStore {
                val store = ComponentStore()
                for (id in 1L..200L) {
                    store.spawn(id,
                        Position(id * 1.5, 100.0, id * 2.5),
                        Velocity(0.0, 0.0, 0.0))
                }
                return store
            }
            override fun registerSystems(scheduler: PhaseScheduler) {
                scheduler.register("KtPhysicsWanderSystem", KtPhysicsWanderSystem(),
                    KtPhysicsWanderSystem.ACCESS, Phase.MOVEMENT, 50)
            }
            override fun ticks() = 50
            @Suppress("UNCHECKED_CAST")
            override fun hashedComponents() =
                listOf(Position::class.java, Velocity::class.java)
                    as List<Class<out Component>>
        }).at(1).at(2).at(4).assertWorldStateHashIdenticalAcrossAllCoreCounts()
    }
}
