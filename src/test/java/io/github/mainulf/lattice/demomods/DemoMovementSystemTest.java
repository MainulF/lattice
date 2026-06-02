package io.github.mainulf.lattice.demomods;

import io.github.mainulf.lattice.ecs.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Gate tests for the DemoMovementSystem reference mod.
 *
 * Thread A (Ecosystem Cut): prove a system defined outside the engine package, using only the
 * public mod-facing API, produces bit-identical output to the engine-internal MovementSystem.
 *
 * Test structure mirrors KtMovementSystemTest (K2 twin equivalence pattern).
 */
class DemoMovementSystemTest {

    // ── Gate 1: non-opaque assertion ──────────────────────────────────────────
    // Guards against the silent-OPAQUE fallback (cls.getField("ACCESS") → null → serial).
    // A hash-only gate cannot detect this — only an explicit assertion can.
    @Test
    void demoMovementSystem_accessIsNonOpaque() {
        assertFalse(DemoMovementSystem.ACCESS.isOpaque(),
            "DemoMovementSystem.ACCESS must be declared — opaque means silent serial fallback");
    }

    // ── Gate 2: ACCESS field is visible to scheduler reflection ───────────────
    // PhaseScheduler.register() resolves ACCESS via cls.getField("ACCESS").
    // Without a public static field named exactly ACCESS, it silently falls back to OPAQUE.
    @Test
    void demoMovementSystem_accessFieldFoundByReflection() throws Exception {
        var field = DemoMovementSystem.class.getField("ACCESS");
        assertFalse(((Access) field.get(null)).isOpaque(),
            "ACCESS must be a public static field resolvable by scheduler reflection");
    }

    // ── Gate 3: twin equivalence — bit-identical to engine MovementSystem ─────
    // Same system ID registered in both runs so any future RNG seeds are identical.
    // Per-tick hash comparison catches any precision or operation-order divergence.
    @Test
    @SuppressWarnings("unchecked")
    void demoMovementSystem_hashIdenticalToMovementSystem() {
        long[] engineHashes = runForHashes(100, 50, scheduler ->
            scheduler.register("MovementSystem", new MovementSystem(),
                MovementSystem.ACCESS, Phase.MOVEMENT, 50));

        long[] modHashes = runForHashes(100, 50, scheduler ->
            scheduler.register("MovementSystem", new DemoMovementSystem(),
                DemoMovementSystem.ACCESS, Phase.MOVEMENT, 50));

        assertArrayEquals(engineHashes, modHashes,
            "DemoMovementSystem hash diverged from MovementSystem — check gravity/friction precision");
    }

    // ── Gate 4: flat hash at 1/2/4 cores ─────────────────────────────────────
    @Test
    @SuppressWarnings("unchecked")
    void demoMovementSystem_flatHashAcrossCoreCounts() {
        DeterminismHarness.replay(new DeterminismHarness.Scenario() {
            @Override public ComponentStore buildStore() { return buildMovementStore(100); }
            @Override public void registerSystems(PhaseScheduler scheduler) {
                scheduler.register("MovementSystem", new DemoMovementSystem(),
                    DemoMovementSystem.ACCESS, Phase.MOVEMENT, 50);
            }
            @Override public int ticks() { return 50; }
            @Override public java.util.List<Class<? extends Component>> hashedComponents() {
                return java.util.List.of(Position.class, Velocity.class);
            }
        }).at(1).at(2).at(4).assertWorldStateHashIdenticalAcrossAllCoreCounts();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static ComponentStore buildMovementStore(int entities) {
        ComponentStore store = new ComponentStore();
        for (long id = 1; id <= entities; id++) {
            store.spawn(id, new Position(id * 1.5, 100.0, id * 2.5), new Velocity(0.0, 0.0, 0.0));
        }
        return store;
    }

    private static long[] runForHashes(int entities, int ticks,
            java.util.function.Consumer<PhaseScheduler> register) {
        ComponentStore store = buildMovementStore(entities);
        long[] log = new long[ticks];
        try (PhaseScheduler scheduler = new PhaseScheduler(store)) {
            register.accept(scheduler);
            for (int t = 0; t < ticks; t++) {
                scheduler.tick();
                log[t] = WorldStateHasher.hash(store, Position.class, Velocity.class);
            }
        }
        return log;
    }
}
