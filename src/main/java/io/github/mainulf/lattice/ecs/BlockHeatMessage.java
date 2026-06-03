package io.github.mainulf.lattice.ecs;

/**
 * Message payload for the block-heat pipeline: staged by heat-emitter systems and
 * delivered to the BLOCK_FX inbox for position-sorted processing (Phase 6).
 */
public record BlockHeatMessage(int sourceX, long targetEntityId, int heat) {}
