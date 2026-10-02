package io.github.mainulf.lattice.testmods.wind

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.ext.*
import io.github.mainulf.lattice.mod.LatticeMod
import io.github.mainulf.lattice.mod.ModContext

/** A per-entity gust, owned by the `wind` mod and read by `drift` (shared mod class loader). */
data class Wind(val dx: Double, val dz: Double) : Component

/** Every positioned entity gets a fresh RNG gust each tick (split-invariant per-entity stream). */
@SystemDef(phase = Phase.AI, priority = 0)
class WindSystem : LatticeSystem {
    companion object {
        @JvmField
        val ACCESS: Access = access {
            reads<Position>()
            writes<Wind>()
        }
    }

    override fun run(view: View, commit: Commit) {
        for (e in view.query(Position::class.java)) {
            val r = view.rng().forEntity(e).random()
            commit.set(e, Wind(r.nextDouble() - 0.5, r.nextDouble() - 0.5))
        }
    }
}

class WindMod : LatticeMod {
    override fun init(ctx: ModContext) {
        ctx.registerSystem("gust") { WindSystem() }
    }
}
