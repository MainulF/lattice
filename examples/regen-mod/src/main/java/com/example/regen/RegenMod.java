package com.example.regen;

import io.github.mainulf.lattice.ecs.Access;
import io.github.mainulf.lattice.ecs.EntityKind;
import io.github.mainulf.lattice.ecs.Health;
import io.github.mainulf.lattice.ecs.Phase;
import io.github.mainulf.lattice.mod.LatticeMod;
import io.github.mainulf.lattice.mod.ModContext;

/**
 * Example Lattice mod: passive mobs slowly regenerate health, and {@code /regen} reports what the
 * engine is doing.
 *
 * <p>The system body runs on Lattice's worker threads, one copy per region, all regions at once.
 * It reads a frozen snapshot through {@code view} and writes only through {@code commit}, so the
 * result is identical on 1 core or 16. Rules: declare every component you read or write in
 * {@link Access}; use {@code StrictMath}, never {@code Math}; draw randomness only from
 * {@code view.rng()}; never touch Minecraft objects from a system.
 */
public final class RegenMod implements LatticeMod {
    private static final float REGEN_PER_TICK = 0.025F;   // half a heart every 2 seconds

    @Override
    public void init(ModContext ctx) {
        ctx.registerSystem("regen", () -> (view, commit) -> {
            for (long e : view.query(EntityKind.class, Health.class)) {
                EntityKind kind = view.get(e, EntityKind.class);
                if (!kind.is(EntityKind.MOB) || kind.is(EntityKind.MONSTER)) continue;
                Health h = view.get(e, Health.class);
                if (h.value() > 0.0F && h.value() < h.max()) {
                    commit.set(e, new Health(StrictMath.min(h.max(), h.value() + REGEN_PER_TICK), h.max()));
                }
            }
        }, Access.builder().reads(EntityKind.class).reads(Health.class).writes(Health.class).build(),
            Phase.AI, 0);

        // Commands and lifecycle hooks run on the main server thread, outside the parallel step.
        ctx.registerCommand("regen", 0, inv -> {
            var s = inv.server();
            inv.reply("regen: " + s.ecsEntities() + " entities, " + s.regions() + " regions on "
                + s.schedulerCores() + " cores, last step " + (s.lastStepNanos() / 1000) + " µs");
            return 1;
        });
        ctx.onServerStarted(s -> System.out.println("[regen] loaded alongside " + s.mods()));
    }
}
