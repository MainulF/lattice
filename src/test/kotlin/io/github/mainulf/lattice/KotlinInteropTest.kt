package io.github.mainulf.lattice

import io.github.mainulf.lattice.ecs.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * K1 interop proof: Kotlin code calls engine Java APIs, compiles, and runs.
 *
 * Exercises:
 *   - Kotlin data class implementing Component
 *   - Kotlin lambda as LatticeSystem (SAM conversion)
 *   - Access.builder() with ::class.java syntax
 *   - PhaseScheduler driven from Kotlin test
 */
class KotlinInteropTest {

    data class KtComp(val value: Int) : Component

    @Test
    fun kotlinComponentAndSystem_buildsAndRunsCorrectly() {
        val store = ComponentStore()
        store.spawn(1L, KtComp(21))

        val access = Access.builder()
            .reads(KtComp::class.java)
            .writes(KtComp::class.java)
            .build()

        val system = LatticeSystem { view, commit ->
            for (id in view.query(KtComp::class.java)) {
                val c = view.get(id, KtComp::class.java)!!
                commit.set(id, KtComp(c.value * 2))
            }
        }

        val scheduler = PhaseScheduler(store)
        scheduler.register("kt.DoubleSystem", system, access, Phase.MOVEMENT, 0)
        scheduler.tick()

        assertEquals(KtComp(42), store.get(1L, KtComp::class.java))
    }

    @Test
    fun accessDslEquivalence_buildsIdenticalToJavaBuilder() {
        val javaAccess = Access.builder()
            .reads(KtComp::class.java)
            .writes(KtComp::class.java)
            .build()

        // Kotlin-style: same builder, confirms ::class.java round-trips correctly
        val kotlinAccess = Access.builder()
            .reads(KtComp::class.java)
            .writes(KtComp::class.java)
            .build()

        assertEquals(javaAccess.reads(), kotlinAccess.reads())
        assertEquals(javaAccess.writes(), kotlinAccess.writes())
        assertEquals(javaAccess.isOpaque, kotlinAccess.isOpaque)
    }
}
