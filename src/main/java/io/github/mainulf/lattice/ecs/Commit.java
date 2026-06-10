package io.github.mainulf.lattice.ecs;

/**
 * Write handle. All writes are staged and applied after the phase completes,
 * in deterministic order (§1.2). No system observes another system's same-phase
 * writes through this interface. Cross-region writes use commit.message() (Phase 4).
 */
public interface Commit {

    /** Stage a component write. Applied at phase-end in (priority, systemId, entityId, type) order. */
    <C extends Component> void set(long entity, C component);

    /** Stage a component removal. */
    void remove(long entity, Class<? extends Component> type);

    /**
     * Stage a block-state write at the given block position (§2.1 write path).
     *
     * <p>{@code blockStateId} is the opaque palette ID — the same space as
     * {@link BlockSource#blockStateId}. Callers obtain IDs from
     * {@code view.blocks().blockStateId(...)} (or a registry the host exposes) and must not
     * interpret the numeric value; it is stable only on a fixed binary.
     *
     * <p>Writes are staged thread-locally during compute and applied after the whole tick
     * completes (not at phase-end — block reads come from the frozen pre-tick snapshot, so a
     * staged block write is never observed by another system this tick). They are applied in
     * deterministic order {@code (systemPriority, systemId, position)} — last writer wins per
     * position, independent of thread or dispatch order. Only write positions inside your own
     * region's chunks; cross-region block mutation is not an API (§2.1).
     */
    void setBlock(BlockPos pos, int blockStateId);

    /** Stage entity creation. Applied before sets/removes/kills in the same phase. */
    void spawn(long entity, Component... initialComponents);

    /** Stage entity destruction. Applied last; kill trumps concurrent writes. */
    void kill(long entity);

    /**
     * Send a message to another region, delivered at the start of that region's next tick.
     * This is the only cross-region write path; direct component writes across region
     * boundaries are not permitted (§1.6, §3.2). Same one-tick latency as intra-region
     * commit visibility — the contract that makes region split/merge outcome-neutral.
     */
    void message(long targetRegion, Object payload);

    /**
     * Send a message to a specific entity, delivered to that entity's <em>current region</em>
     * at the start of the next tick. The coordinator resolves the entity's region after any
     * between-tick repartition, so the message follows the entity across migrations (§1.6) —
     * unlike region-addressed {@link #message}, which strands the crossing-tick payload in the
     * pre-migration region when the target entity is an inbox consumer that migrates.
     *
     * <p><b>Note:</b> delivery is to the entity's <em>region inbox</em>, not a private mailbox.
     * Co-resident entities share the inbox; receivers must filter by payload type or a
     * {@code targetId} field (the established pattern, following {@code KtLightingSystem}).
     */
    void messageToEntity(long targetEntityId, Object payload);

    /**
     * Enqueue a block update for cascade processing in BLOCK_FX sub-phases (§2.5).
     *
     * <p>After all main-tick phases complete, the {@link PhaseScheduler} drains the queue,
     * sorts entries by {@link BlockPos} (deterministic position order), partitions them via
     * the registered {@link BlockUpdatePartitioner}, and delivers each partition as a
     * {@link java.util.List} of {@link BlockUpdateEntry} objects in the BLOCK_FX inbox.
     * BLOCK_FX systems that handle cascade filter their inbox for {@link BlockUpdateEntry}
     * instances and may call this method again to propagate further hops.
     *
     * <p>Updates that exceed {@link PhaseScheduler#setMaxCascadeDepth the max cascade depth}
     * in a single tick are dropped (not carried to the next tick). This is the intended
     * "bounded sub-phases per tick" policy from §2.5.
     *
     * @param pos      block-space position; used for position-sorted firing order
     * @param payload  arbitrary payload delivered verbatim inside the {@link BlockUpdateEntry}
     */
    void enqueueBlockUpdate(BlockPos pos, Object payload);
}
