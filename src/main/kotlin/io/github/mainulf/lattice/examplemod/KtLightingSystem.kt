package io.github.mainulf.lattice.examplemod

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.ext.*

/**
 * Stateless Starlight-style lighting (§2.4) — example Kotlin mod system.
 *
 * Demonstrates the §1.6 uniform-interaction model: both intra-region and cross-region
 * light propagation use commit.message() + view.inbox(), so region boundaries are
 * outcome-neutral. Both paths incur the same one-tick deferred latency; no global
 * engine state; no special cross-region code path.
 *
 * Source entities (have BlockState.lightLevel > 0): send a LightPayload message
 * to the configured receiver each tick.
 *
 * Receiver entities (have LightData): apply any incoming LightPayload messages
 * addressed to them from view.inbox().
 *
 * The receiverRegionId/receiverEntityId are PoC configuration — a full implementation
 * would embed neighbor coordinates in a LightNeighbor component.
 */
@SystemDef(phase = Phase.LIGHTING, priority = 0)
class KtLightingSystem(
    private val receiverEntityId: Long,
    private val receiverRegionId: Long
) : LatticeSystem {

    companion object {
        @JvmField
        val ACCESS: Access = access {
            reads<BlockState>()
            writes<LightData>()
        }
    }

    override fun run(view: View, commit: Commit) {
        // Source side: propagate light via deferred message (intra and cross-region identical path).
        for (id in view.query<BlockState>()) {
            val bs = view.get<BlockState>(id)!!
            if (bs.lightLevel > 0) {
                commit.message(receiverRegionId, LightPayload(receiverEntityId, bs.lightLevel))
            }
        }

        // Receive side: apply incoming light from inbox.
        val receivers = view.query<LightData>()
        for (msg in view.inbox()) {
            if (msg is LightPayload && receivers.contains(msg.targetEntityId)) {
                commit.set(msg.targetEntityId, LightData(msg.level))
            }
        }
    }
}

/** Message payload — carries the target entity ID and light level. Not a Component. */
data class LightPayload(val targetEntityId: Long, val level: Int)
