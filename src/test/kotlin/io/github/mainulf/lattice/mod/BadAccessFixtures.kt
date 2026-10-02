package io.github.mainulf.lattice.mod

import io.github.mainulf.lattice.ecs.*
import io.github.mainulf.lattice.ext.*

/** ACCESS in a companion WITHOUT @JvmField: a private static field — must fail loudly, not run opaque. */
@SystemDef(phase = Phase.AI)
class NoJvmFieldSystem : LatticeSystem {
    companion object {
        val ACCESS: Access = access { reads<Position>() }
    }
    override fun run(view: View, commit: Commit) {}
}

class NoJvmFieldMod : LatticeMod {
    override fun init(ctx: ModContext) {
        ctx.registerSystem("bad") { NoJvmFieldSystem() }
    }
}
