package io.github.mainulf.lattice.testmods.drift;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.Position;
import io.github.mainulf.lattice.mod.LatticeMod;
import io.github.mainulf.lattice.mod.ModContext;
import io.github.mainulf.lattice.testmods.wind.Wind;

/** Java mod depending on {@code wind}: moves each entity by its gust. */
public final class DriftMod implements LatticeMod {
    @Override
    public void init(ModContext ctx) {
        ctx.registerSystem("push", () -> (view, commit) -> {
            for (long e : view.query(Position.class, Wind.class)) {
                Position p = view.get(e, Position.class);
                Wind w = view.get(e, Wind.class);
                commit.set(e, new Position(p.x() + w.getDx(), p.y(), p.z() + w.getDz()));
            }
        }, Access.builder().reads(Wind.class).reads(Position.class).writes(Position.class).build(),
            Phase.MOVEMENT, 0);
    }
}
