package io.github.mainulf.lattice.testmods.herd;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.EntityKind;
import io.github.mainulf.lattice.ecs.Health;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.ecs.Velocity;
import io.github.mainulf.lattice.mod.LatticeMod;
import io.github.mainulf.lattice.mod.ModContext;

import java.util.SplittableRandom;

/**
 * Behaviour-changing live mod for the §3 entity-API gates: each tick every non-player living
 * entity has a 1-in-8 chance (its own split-invariant RNG stream) to hop, and armor stands
 * slowly lose health. Both must reach the real entities and replay identically on any core count.
 */
public final class HerdMod implements LatticeMod {
    @Override
    public void init(ModContext ctx) {
        ctx.registerSystem("hop", () -> (view, commit) -> {
            for (long e : view.query(EntityKind.class, Velocity.class)) {
                EntityKind k = view.get(e, EntityKind.class);
                if (!k.is(EntityKind.LIVING) || k.is(EntityKind.PLAYER)) continue;
                SplittableRandom r = view.rng().forEntity(e).random();
                if (r.nextInt(8) == 0) {
                    Velocity v = view.get(e, Velocity.class);
                    commit.set(e, new Velocity(v.dx() + 0.1, 0.42, v.dz()));
                }
            }
        }, Access.builder().reads(EntityKind.class).reads(Velocity.class).writes(Velocity.class).build(),
            Phase.AI, 0);
        ctx.registerSystem("wear", () -> (view, commit) -> {
            for (long e : view.query(EntityKind.class, Health.class)) {
                if (!view.get(e, EntityKind.class).type().equals("minecraft:armor_stand")) continue;
                Health h = view.get(e, Health.class);
                if (h.value() > 1.0F) commit.set(e, new Health(h.value() - 0.05F, h.max()));
            }
        }, Access.builder().reads(EntityKind.class).reads(Health.class).writes(Health.class).build(),
            Phase.AI, 1);
        // M3: a command and lifecycle hooks (run on the global thread, never inside systems).
        ctx.registerCommand("herd", 0, inv -> {
            inv.reply("herd: " + inv.server().ecsEntities() + " ECS entities on " + inv.server().regions()
                + " regions, tick " + inv.server().tick() + (inv.args().isEmpty() ? "" : ", args=" + inv.args()));
            return 1;
        });
        ctx.onServerStarted(s -> System.out.println("[herd] server started: mods=" + s.mods()));
        ctx.onTickEnd(s -> { if (s.tick() == 10) System.out.println("[herd] tick-end 10"); });
        ctx.onServerStopping(s -> System.out.println("[herd] stopping at tick " + s.tick()));
    }
}
