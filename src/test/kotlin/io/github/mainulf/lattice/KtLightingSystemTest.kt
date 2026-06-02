package io.github.mainulf.lattice

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.examplemod.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * 4d.§2.4 gate: stateless lighting system is deterministic and satisfies §1.6.
 *
 * Key invariant tested: cross-region light propagation (via deferred commit.message)
 * is outcome-identical to intra-region propagation, because both paths use the same
 * uniform deferred-message model — same one-tick latency, same inbox ordering.
 */
class KtLightingSystemTest {

    @Test
    fun ktLightingSystem_accessIsNonOpaque() {
        assertFalse(KtLightingSystem.ACCESS.isOpaque)
    }

    /**
     * Single-region: source (entity 0, BlockState(15)) propagates light to receiver
     * (entity 1, LightData) via self-message. Hash must be flat across B-axis core counts.
     * RegionCoordinator is required because the self-message needs coordinator routing
     * to arrive in the next tick's inbox.
     */
    @Test
    fun ktLightingSystem_flatHashAcrossCoreCounts() {
        // Both entities carry BlockState + LightData so precomputeMatchingEntities
        // (store.query(reads ∪ writes) = store.query(BlockState, LightData)) finds them.
        // Entity 0 is the source (lightLevel=15); entity 1 is the receiver (lightLevel=0).
        fun runAt(schedCores: Int): LongArray {
            val store = ComponentStore()
            store.spawn(0L, BlockState(15), LightData(0))
            store.spawn(1L, BlockState(0),  LightData(0))
            val sched = PhaseScheduler(store).also { it.setParallelism(schedCores) }
            val region = Region(0L, store, sched)
            region.scheduler().register(
                "lighting", KtLightingSystem(1L, 0L),
                KtLightingSystem.ACCESS, Phase.LIGHTING, 0
            )
            val hashes = LongArray(10)
            RegionCoordinator().use { coord ->
                coord.addRegion(region)
                repeat(10) { t ->
                    coord.tick()
                    hashes[t] = WorldStateHasher.hash(store, LightData::class.java)
                }
            }
            return hashes
        }

        val h1 = runAt(1)
        val h2 = runAt(2)
        val h4 = runAt(4)
        assertArrayEquals(h1, h2, "1-core vs 2-core hash diverge")
        assertArrayEquals(h1, h4, "1-core vs 4-core hash diverge")
        // Also verify state actually changed (light propagated by tick 2)
        assertNotEquals(h1[0], h1[1], "LightData must change after first message delivery")
    }

    /**
     * §1.6 oracle: cross-region light propagation must be outcome-identical to
     * intra-region. Both configs use commit.message() + view.inbox() with one-tick
     * latency — the region boundary changes scheduling but not results.
     *
     * Config A (intra): entity 0 (source) and entity 1 (receiver) in region 0.
     * Config B (cross): entity 0 in region 0, entity 1 in region 1.
     * Both run 8 ticks; entity 1's LightData.level must match tick-for-tick.
     */
    @Test
    fun ktLightingSystem_crossRegionEquivalentToIntraRegion() {
        val ticks = 8

        // Config A: intra-region
        val intraLevels = mutableListOf<Int>()
        run {
            val store = ComponentStore()
            store.spawn(0L, BlockState(15), LightData(0))
            store.spawn(1L, BlockState(0),  LightData(0))
            val r0 = Region(0L, store, PhaseScheduler(store))
            r0.scheduler().register(
                "lighting", KtLightingSystem(1L, 0L),
                KtLightingSystem.ACCESS, Phase.LIGHTING, 0
            )
            RegionCoordinator().use { coord ->
                coord.addRegion(r0)
                repeat(ticks) {
                    coord.tick()
                    intraLevels += store.get(1L, LightData::class.java)?.level ?: -1
                }
            }
        }

        // Config B: cross-region — entity 0 in region 0, entity 1 in region 1
        val crossLevels = mutableListOf<Int>()
        run {
            val store0 = ComponentStore(); store0.spawn(0L, BlockState(15), LightData(0))
            val store1 = ComponentStore(); store1.spawn(1L, BlockState(0),  LightData(0))
            val r0 = Region(0L, store0, PhaseScheduler(store0))
            val r1 = Region(1L, store1, PhaseScheduler(store1))
            r0.scheduler().register(
                "lighting", KtLightingSystem(1L, 1L),
                KtLightingSystem.ACCESS, Phase.LIGHTING, 0
            )
            r1.scheduler().register(
                "lighting", KtLightingSystem(1L, 1L),
                KtLightingSystem.ACCESS, Phase.LIGHTING, 0
            )
            RegionCoordinator().use { coord ->
                coord.addRegion(r0)
                coord.addRegion(r1)
                repeat(ticks) {
                    coord.tick()
                    crossLevels += store1.get(1L, LightData::class.java)?.level ?: -1
                }
            }
        }

        assertEquals(intraLevels, crossLevels,
            "Cross-region lighting must be outcome-identical to intra-region (§1.6). " +
            "intra=$intraLevels cross=$crossLevels")
    }
}
