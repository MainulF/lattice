package io.github.mainulf.lattice.ecs;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Deterministic, cross-region item-stack merge resolver (B1).
 *
 * <p>Vanilla {@code ItemEntity.mergeWithNeighbours()} merges same-tick, synchronously, inside
 * each item's own {@code tick()} call. A per-region {@link LatticeSystem} cannot reproduce that
 * across a region boundary: per-region reads/writes are scoped to one region's frozen pre-phase
 * snapshot (§1.2), so the only cross-region path available to a system is
 * {@code commit.message}/{@code commit.messageToEntity} — both one-tick latency by design
 * (§1.6). Forcing the interaction through that path would either merge co-regional pairs one
 * tick earlier than cross-regional pairs (breaking §1.6) or delay co-regional pairs by a tick to
 * match (breaking vanilla parity). {@link MergeSystem} is wired as a
 * {@link RegionCoordinator.MergeResolver} instead — a global, non-region-scoped hook — so a
 * merge decision never depends on which region a candidate lives in.
 *
 * <h2>Algorithm (mirrors {@code ItemEntity.mergeWithNeighbours}/{@code tryToMerge}/{@code merge})</h2>
 * <ol>
 *   <li>Collect every entity carrying {@link Position}, {@link ItemKey}, {@link StackCount} and
 *       {@link MaxStackSize} across all regions, sorted by entity id — the engine's deterministic
 *       proxy for vanilla's per-tick entity iteration order (validated against the live
 *       replayDiff merge oracle).
 *   <li>Advance each candidate's {@link MergeCadence} (when seeded) and compute whether it is
 *       eligible to <em>scan</em> for neighbours this tick: vanilla's
 *       {@code this.tickCount % rate == 0}, {@code rate = crossedIntegerBoundaryThisTick ? 2 : 40}.
 *       This gate applies only to the scanning side ("this"), never to a found neighbour
 *       ("other") — matching {@code ItemEntity.mergeWithNeighbours}'s
 *       {@code getEntitiesOfClass(..., other -> other != this && other.isMergable())} predicate,
 *       which carries no rate check.
 *   <li>For each scan-eligible entity ("this"), in id order — skipped if already dissolved
 *       earlier this resolution or ineligible (see {@link #isMergable}) — scan candidates
 *       ("other"), also in id order, within vanilla's actual merge range: a strict AABB overlap
 *       between {@code this.getBoundingBox().inflate(0.5, 0.0, 0.5)} and the neighbour's own
 *       (non-inflated) box, which for two equal-sized {@code EntityType.ITEM} boxes
 *       (0.25 wide, 0.25 tall) reduces to a per-axis centre distance strictly less than
 *       {@code |dx|,|dz| < 0.75} and {@code |dy| < 0.25} (see {@link #MERGE_RANGE_XZ}/
 *       {@link #MERGE_RANGE_Y}) — not the naive {@code inflate} amount alone.
 *   <li>A pair with equal {@link ItemKey} and combined count fitting under the "other" side's
 *       {@link MaxStackSize} (matching vanilla's {@code areMergable}, gated on
 *       {@code otherItemStack.getMaxStackSize()}) merges. The strictly-greater-count entity
 *       absorbs; on a tied count "other" absorbs — the empirically-verified vanilla tie-break
 *       (the later-iterated entity wins ties; see the live merge oracle).
 *   <li>Because {@code areMergable} already requires the combined count to fit under the max,
 *       the transfer is always total — the donor is always fully absorbed and marked
 *       {@link MergeDissolved} (there is no vanilla path where {@code mergeWithNeighbours}
 *       partially fills a stack; that only happens via the separate pickup-merge code path,
 *       which this system does not model). {@link MergeDissolved} is translated to a real MC
 *       discard by {@code LatticeServer.applyToMC}, mirroring {@link Despawn}.
 *   <li>The absorber also takes {@code min(age)} / {@code max(pickupDelay)} from the donor when
 *       those optional components are present, mirroring {@code toItem.age = Math.min(...)} /
 *       {@code toItem.pickupDelay = Math.max(...)}.
 * </ol>
 *
 * <h2>Honest scope</h2>
 * <ul>
 *   <li>Does not model {@code ItemEntity.target} (thrower identity) — every entity is treated as
 *       having an equal (absent) target. Fine for every current oracle scenario; two items
 *       thrown by different players would incorrectly be allowed to merge.
 *   <li>"Other" is scanned in entity-id order, not vanilla's live spatial-index order. Validated
 *       correct for the two-item live oracle; a tick with three or more mutually-mergeable
 *       candidates is not proven bit-identical to vanilla's internal iteration order.
 * </ul>
 */
public final class MergeSystem implements RegionCoordinator.MergeResolver {

    // Vanilla's merge-range test is an AABB overlap — this.getBoundingBox().inflate(0.5, 0.0, 0.5)
    // strictly intersecting the neighbour's own (non-inflated) box (AABB.intersects uses strict
    // < / >) — not a centre-point distance. EntityType.ITEM is sized(0.25, 0.25) (width, height),
    // so for two same-sized item boxes the strict-overlap condition reduces to a per-axis centre
    // distance of |d| < axisSize + inflateAmount. Hardcoding the item's half-extents here is fair:
    // MergeSystem is already the item-specific policy layer (mechanism is the MergeResolver hook).
    private static final double ITEM_WIDTH  = 0.25; // EntityType.ITEM .sized(0.25F, 0.25F)
    private static final double ITEM_HEIGHT = 0.25;
    private static final double MERGE_RANGE_XZ = ITEM_WIDTH  + 0.5; // width + inflate(0.5, _, 0.5)
    private static final double MERGE_RANGE_Y  = ITEM_HEIGHT + 0.0; // height + inflate(_, 0.0, _)

    @Override
    public void resolve(List<ComponentStore> storesByRegion) {
        TreeMap<Long, ComponentStore> byId = new TreeMap<>();
        for (ComponentStore store : storesByRegion) {
            for (long id : store.query(Position.class, ItemKey.class, StackCount.class, MaxStackSize.class)) {
                byId.put(id, store);
            }
        }
        if (byId.size() < 2) return;

        List<Long> ids = new ArrayList<>(byId.keySet());
        boolean[] dissolved = new boolean[ids.size()];
        boolean[] scanEligible = new boolean[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            scanEligible[i] = advanceCadenceAndCheckEligible(byId.get(ids.get(i)), ids.get(i));
        }

        for (int i = 0; i < ids.size(); i++) {
            if (dissolved[i] || !scanEligible[i]) continue;
            long thisId = ids.get(i);
            ComponentStore thisStore = byId.get(thisId);
            if (!isMergable(thisStore, thisId)) continue;
            Position thisPos = thisStore.get(thisId, Position.class);
            ItemKey thisKey = thisStore.get(thisId, ItemKey.class);

            for (int j = 0; j < ids.size(); j++) {
                if (j == i || dissolved[j]) continue;
                long otherId = ids.get(j);
                ComponentStore otherStore = byId.get(otherId);
                if (!isMergable(otherStore, otherId)) continue;

                Position otherPos = otherStore.get(otherId, Position.class);
                if (Math.abs(thisPos.x() - otherPos.x()) >= MERGE_RANGE_XZ) continue;
                if (Math.abs(thisPos.y() - otherPos.y()) >= MERGE_RANGE_Y)  continue;
                if (Math.abs(thisPos.z() - otherPos.z()) >= MERGE_RANGE_XZ) continue;

                ItemKey otherKey = otherStore.get(otherId, ItemKey.class);
                if (thisKey.key() != otherKey.key()) continue;

                // Re-fetched every iteration: an entity's own count can change across multiple
                // pairings within this same resolution pass (mirrors vanilla's live ItemStack
                // reads inside tryToMerge, called once per neighbour).
                StackCount thisCount  = thisStore.get(thisId, StackCount.class);
                StackCount otherCount = otherStore.get(otherId, StackCount.class);
                MaxStackSize otherMax = otherStore.get(otherId, MaxStackSize.class);
                // areMergable gates on the "other" side's max stack size, matching vanilla.
                // No partial merge: mergeWithNeighbours never fills partway (see class javadoc).
                if (thisCount.count() + otherCount.count() > otherMax.value()) continue;

                boolean thisAbsorbs = otherCount.count() < thisCount.count(); // tie -> other absorbs
                long absorberId = thisAbsorbs ? thisId : otherId;
                long donorId    = thisAbsorbs ? otherId : thisId;
                ComponentStore absorberStore = thisAbsorbs ? thisStore  : otherStore;
                ComponentStore donorStore    = thisAbsorbs ? otherStore : thisStore;
                int combined = thisCount.count() + otherCount.count();

                absorberStore.set(absorberId, new StackCount(combined));
                mergeAgePickup(absorberStore, absorberId, donorStore, donorId);
                donorStore.set(donorId, new MergeDissolved());
                if (donorId == thisId) dissolved[i] = true; else dissolved[j] = true;

                if (donorId == thisId) break; // "this" was dissolved — stop scanning its neighbours
            }
        }
    }

    /**
     * Advances {@link MergeCadence} (tickCount + previous position) for one entity and returns
     * whether it is eligible to scan for neighbours this tick. When {@link MergeCadence} is not
     * seeded (e.g. a unit test exercising merge arithmetic directly), cadence gating is skipped
     * entirely and the entity is always eligible — see class javadoc "honest scope".
     */
    private static boolean advanceCadenceAndCheckEligible(ComponentStore store, long id) {
        MergeCadence prev = store.get(id, MergeCadence.class);
        if (prev == null) return true;
        Position pos = store.get(id, Position.class);
        int tickCount = prev.tickCount() + 1;
        boolean moved = Math.floor(prev.prevX()) != Math.floor(pos.x())
                     || Math.floor(prev.prevY()) != Math.floor(pos.y())
                     || Math.floor(prev.prevZ()) != Math.floor(pos.z());
        int rate = moved ? 2 : 40;
        store.set(id, new MergeCadence(tickCount, pos.x(), pos.y(), pos.z()));
        return tickCount % rate == 0;
    }

    /** Mirrors vanilla {@code ItemEntity.isMergable()}. Optional components (not yet seeded by
     *  every carve combination) are treated as non-restricting when absent. */
    private static boolean isMergable(ComponentStore store, long id) {
        StackCount count = store.get(id, StackCount.class);
        MaxStackSize max = store.get(id, MaxStackSize.class);
        if (count == null || max == null || count.count() >= max.value()) return false;
        PickupDelay pd = store.get(id, PickupDelay.class);
        if (pd != null && pd.value() == PickupDelay.INFINITE) return false;
        Age age = store.get(id, Age.class);
        if (age != null && (age.value() == LifetimeSystem.INFINITE_LIFETIME || age.value() >= LifetimeSystem.LIFETIME)) return false;
        return true;
    }

    /** Mirrors {@code toItem.age = Math.min(...)} / {@code toItem.pickupDelay = Math.max(...)}. */
    private static void mergeAgePickup(ComponentStore absorberStore, long absorberId,
                                        ComponentStore donorStore, long donorId) {
        Age absorberAge = absorberStore.get(absorberId, Age.class);
        Age donorAge    = donorStore.get(donorId, Age.class);
        if (absorberAge != null && donorAge != null) {
            absorberStore.set(absorberId, new Age(Math.min(absorberAge.value(), donorAge.value())));
        }
        PickupDelay absorberPd = absorberStore.get(absorberId, PickupDelay.class);
        PickupDelay donorPd    = donorStore.get(donorId, PickupDelay.class);
        if (absorberPd != null && donorPd != null) {
            absorberStore.set(absorberId, new PickupDelay(Math.max(absorberPd.value(), donorPd.value())));
        }
    }
}
