package io.github.mainulf.lattice.ecs;

import java.util.Iterator;
import java.util.List;

/**
 * §2.5 sub-track D: Lattice-owned scheduled-tick firing for {@code FallingBlock}. Vanilla's own
 * {@code LevelTicks} registration is suppressed for carved falling-block placements (see the
 * {@code FallingBlock.java} patch) — this system is the sole driver of "when is this position's
 * pending fall due, and is it still eligible," reading eligibility from the frozen per-region
 * block snapshot rather than a live {@code Level}.
 *
 * <p>No {@code ACCESS} field with component reads/writes → opaque by convention, like
 * {@link BlockCopySystem}: the pending/resolved lists are position-keyed host state, not ECS
 * components, so this system runs once per tick on the caller thread regardless of scheduler
 * fan-out.
 *
 * <p>Honest scope: eligibility is narrowed to "is the position below air" ({@code blockStateId
 * == 0}), not vanilla's full {@code FallingBlock.isFree} (air, fire, liquid, or replaceable) —
 * {@link BlockSource} is deliberately MC-free (§2.1) and does not expose tags/fluid state. Fire,
 * liquid, and replaceable-block variants are out of scope for this increment.
 */
public final class FallingBlockFxSystem implements LatticeSystem {

    /** Opaque access — runs exactly once per tick on the caller thread; see class javadoc. */
    public static final Access ACCESS = Access.OPAQUE;

    /** Air's opaque block-state ID — matches {@code Block.getId(Blocks.AIR.defaultBlockState())}. */
    private static final int AIR_STATE_ID = 0;

    private final List<PendingFall> pending;
    private final List<ResolvedFall> resolved;

    public FallingBlockFxSystem(List<PendingFall> pending, List<ResolvedFall> resolved) {
        this.pending = pending;
        this.resolved = resolved;
    }

    @Override
    public void run(View view, Commit commit) {
        Iterator<PendingFall> it = pending.iterator();
        while (it.hasNext()) {
            PendingFall p = it.next();
            if (--p.remainingDelay > 0) continue;
            it.remove();
            if (view.blocks().blockStateId(p.x, p.y - 1, p.z) == AIR_STATE_ID) {
                resolved.add(new ResolvedFall(p.x, p.y, p.z, p.sourceStateId));
            }
            // Not free: vanilla's FallingBlock.tick() does nothing and does not re-schedule —
            // mirrored here by simply dropping the entry (no re-add to pending).
        }
    }
}
