package io.github.mainulf.lattice.ecs;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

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
 * <p><b>Same-tick cascade (session 61):</b> vanilla drains its scheduled-tick queue with live,
 * mid-tick block-state re-reads, so a stack of independently-scheduled falling blocks can resolve
 * within one game tick — a later entry sees an earlier entry's fall in the same drain. This
 * system reproduces that by fixpoint: after the delay countdown, entries due this tick are
 * re-scanned against a local "vacated this tick" overlay (positions resolved earlier in this same
 * pass) layered on top of the frozen snapshot, repeating until a full pass resolves nothing new.
 * The overlay is local to one {@code run()} call and never touches the shared {@link BlockSource}
 * — other systems in this phase still see only the frozen pre-tick snapshot, preserving §1's
 * compute/commit split. Only intra-region cascades are covered this way; a cascade spanning two
 * regions (the falling block and the block above it owned by different regions) is untouched —
 * see DECISIONS.md, session 60/61.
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
        BlockSource blocks = view.blocks();

        // Pass 1: decrement delay once per real tick, collect entries due now.
        List<PendingFall> due = new java.util.ArrayList<>();
        Iterator<PendingFall> it = pending.iterator();
        while (it.hasNext()) {
            PendingFall p = it.next();
            if (--p.remainingDelay > 0) continue;
            it.remove();
            due.add(p);
        }

        // Pass 2: same-tick fixpoint. A position vacated by an earlier-resolved fall in this
        // same pass must be visible to a later due entry's eligibility check, matching vanilla's
        // live mid-tick re-read (see class javadoc). The overlay is purely local to this call.
        Set<Long> vacatedThisTick = new HashSet<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            Iterator<PendingFall> dueIt = due.iterator();
            while (dueIt.hasNext()) {
                PendingFall p = dueIt.next();
                long belowKey = packPos(p.x, p.y - 1, p.z);
                boolean free = vacatedThisTick.contains(belowKey)
                    || blocks.blockStateId(p.x, p.y - 1, p.z) == AIR_STATE_ID;
                if (free) {
                    resolved.add(new ResolvedFall(p.x, p.y, p.z, p.sourceStateId, p.seq));
                    vacatedThisTick.add(packPos(p.x, p.y, p.z));
                    dueIt.remove();
                    changed = true;
                }
                // Not free (yet): vanilla's FallingBlock.tick() does nothing and does not
                // re-schedule. If a later pass this tick vacates its below position, `changed`
                // brings it back into consideration; otherwise it's dropped, not retried.
            }
        }
    }

    private static long packPos(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFF);
    }
}
