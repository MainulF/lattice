package io.github.mainulf.lattice.ecs;

/**
 * Per-entity merge-check cadence state, mirroring vanilla {@code Entity.tickCount} and the
 * {@code xo/yo/zo} previous-tick position fields that {@code ItemEntity.tick()} uses to gate
 * {@code mergeWithNeighbours()}: vanilla only scans for neighbours when
 * {@code tickCount % rate == 0}, where {@code rate} is 2 if the entity crossed an integer block
 * boundary this tick (else 40). Seeded once at spawn ({@code tickCount=0}, position = spawn
 * position, matching vanilla's construction-time {@code xo=x}); advanced once per tick by
 * {@link MergeSystem}.
 *
 * <p>Optional: when absent (e.g. in a unit test that never seeds it), {@link MergeSystem}
 * treats the entity as unconditionally scan-eligible — this component only exists to reproduce
 * vanilla's exact tick timing on the live server path.
 */
public record MergeCadence(int tickCount, double prevX, double prevY, double prevZ) implements Component {}
