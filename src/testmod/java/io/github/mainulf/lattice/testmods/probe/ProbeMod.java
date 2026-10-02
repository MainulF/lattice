package io.github.mainulf.lattice.testmods.probe;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.Position;
import io.github.mainulf.lattice.mod.LatticeMod;
import io.github.mainulf.lattice.mod.ModContext;

/** Read-only live probe: logs how many positioned entities each region's instance sees. Writes nothing. */
public final class ProbeMod implements LatticeMod {
    @Override
    public void init(ModContext ctx) {
        ctx.registerSystem("count", () -> (view, commit) -> {
            int n = view.query(Position.class).length;
            if (n > 0) System.out.println("[probe] saw " + n + " entities");
        }, Access.builder().reads(Position.class).build(), Phase.INPUT, 0);
    }
}
