package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.BlockSource;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Region-owned block storage and per-tick frozen snapshot (§2.1 deep cleanse step 2).
 *
 * <h2>Ownership model</h2>
 * <p>The engine owns the block storage for its region. Block writes staged by ECS systems
 * via {@link io.github.mainulf.lattice.ecs.Commit#setBlock} are applied here through
 * {@link #applyBlockWrite} — the engine's view of blocks is authoritative and does not
 * re-read from the MC {@code Level} every tick.
 *
 * <p>Initial seeding uses {@link #capture} (called once when new chunks are loaded); after
 * that, {@link #beginTick} replaces the old {@code clear()+capture()} pair. {@code beginTick}
 * does NOT wipe owned block data — it only resets auxiliary per-tick metadata (heightmaps)
 * that must be re-read from MC each tick because the engine does not yet own that path.
 * Owned section data persists across tick boundaries.
 *
 * <h2>Thread safety</h2>
 * <p>{@link #capture} and {@link #beginTick} must be called on the global tick thread before
 * {@code coordinator.tick()}. After that, all reads are safe from any thread (data is frozen
 * during the compute phase). {@link #applyBlockWrite} is called by the host after
 * {@code coordinator.tick()} completes, also on the global tick thread — never during compute.
 *
 * <h2>Air default</h2>
 * <p>Positions in sections that were never written or captured return
 * {@code Blocks.AIR.defaultBlockState()}, matching what a live {@code Level.getBlockState}
 * returns for those positions.
 *
 * <h2>Backward compatibility</h2>
 * <p>{@link #clear()} is kept for tests and one-shot scenarios that do not use the owned
 * storage model. Production code should use {@link #beginTick()} instead.
 */
public final class RegionBlockSnapshot implements BlockSource {

    /** sectionKey → frozen {@link LevelChunkSection} copy. Key = {@link SectionPos#asLong}. */
    private final Map<Long, LevelChunkSection> sections = new HashMap<>();
    /**
     * chunkKey → WORLD_SURFACE heights[256].
     * Index = {@code (localX * 16 + localZ)}; value = {@link Level#getHeight} result.
     * Key = {@link ChunkPos#pack(int, int)}.
     */
    private final Map<Long, int[]> heightMap = new HashMap<>();
    /**
     * Chunks {@link #capture}d since the last {@link #clear()} (key = {@link ChunkPos#pack}).
     * Distinguishes "captured, all-air section" from "never captured" — both read as air.
     */
    private final Set<Long> capturedChunks = new HashSet<>();

    /**
     * Discard all owned block data and height data. After this call the snapshot is empty
     * and all reads return AIR/0.
     *
     * <p><b>Prefer {@link #beginTick()} in production code.</b> {@code clear()} is retained
     * for tests and one-shot scenarios where a fully-fresh state is required. Calling
     * {@code clear()} before {@code capture()} re-seeds from MC (the old behaviour); calling
     * {@link #beginTick()} instead keeps owned block data and only resets height data.
     */
    public void clear() {
        sections.clear();
        heightMap.clear();
        capturedChunks.clear();
    }

    /**
     * §1.6 chunk-ownership change: move every owned section (with any engine writes it holds),
     * height column and captured mark of a chunk that {@code ownerOfChunk} no longer assigns to
     * {@code self} into the new owner's snapshot. Ownership transfers; nothing is re-read from
     * MC, and this snapshot keeps no stale copy a later read could see. A section the new owner
     * already holds is kept (its copy is at least as current). Global tick thread, between ticks.
     */
    public void handOffChunks(java.util.function.IntBinaryOperator ownerOfChunk, int self,
                              RegionBlockSnapshot[] all) {
        sections.entrySet().removeIf(en -> {
            long k = en.getKey();
            int owner = ownerOfChunk.applyAsInt(SectionPos.x(k), SectionPos.z(k));
            if (owner == self) return false;
            all[owner].sections.putIfAbsent(k, en.getValue());
            return true;
        });
        heightMap.entrySet().removeIf(en -> {
            int owner = ownerOfChunk.applyAsInt(ChunkPos.getX(en.getKey()), ChunkPos.getZ(en.getKey()));
            if (owner == self) return false;
            all[owner].heightMap.putIfAbsent(en.getKey(), en.getValue());
            return true;
        });
        capturedChunks.removeIf(k -> {
            int owner = ownerOfChunk.applyAsInt(ChunkPos.getX(k), ChunkPos.getZ(k));
            if (owner == self) return false;
            all[owner].capturedChunks.add(k);
            return true;
        });
    }

    /** Whether {@link #capture} has seeded this chunk's sections (since the last {@link #clear()}). */
    public boolean hasChunk(int cx, int cz) {
        return capturedChunks.contains(ChunkPos.pack(cx, cz));
    }

    /**
     * Prepare for the next tick without discarding owned block data (§2.1 ownership model).
     *
     * <p>This replaces the old {@code clear()+capture()} pair for ticks after the initial seed.
     * Only height data is reset (because the engine does not yet own the heightmap path); owned
     * block sections are preserved so that block writes applied in the previous tick remain
     * readable in the next tick without an MC round-trip.
     *
     * <p>After this call, {@link #capture} may optionally be called for newly-loaded chunks
     * whose sections are not yet in the owned storage. For already-owned sections, capture
     * would overwrite with a fresh MC copy — avoid calling capture for positions already owned
     * unless a forced re-sync with MC is intentional.
     *
     * <p>Must be called on the global tick thread before {@code coordinator.tick()}.
     */
    public void beginTick() {
        heightMap.clear();  // heightmap is re-read from MC each tick (not yet engine-owned)
        // sections are intentionally NOT cleared — owned block data persists across ticks.
    }

    /**
     * Adopt a freshly-read section from {@link #capture} without clobbering a section already
     * owned at the same key (§2.1 step 3).
     *
     * <p>A section already in {@code sections} may hold writes applied via
     * {@link #applyBlockWrite} since it was first captured — those writes are the engine's
     * authoritative state and must not be overwritten by a re-read from {@code Level}. A section
     * not yet owned has no such writes to protect, so the freshly-read copy is adopted as-is.
     */
    private void adoptCapturedSection(long sectionKey, LevelChunkSection freshlyRead) {
        sections.putIfAbsent(sectionKey, freshlyRead);
    }

    /**
     * Apply a block-state write to the engine's owned block storage (§2.1 ownership).
     *
     * <p>Called by the host ({@link LatticeServer#applyBlockWrites}) after {@code coordinator.tick()}
     * completes, once per staged {@link io.github.mainulf.lattice.ecs.Commit#setBlock} op.
     * This makes the engine's storage authoritative for the written position: subsequent ticks
     * read the engine-owned value directly without re-reading from the MC {@code Level}.
     *
     * <p>If the target section does not yet exist in the owned storage, it is created fresh
     * (all-air default) and the write is applied. This covers the case where a system writes
     * a block to a chunk that was not pre-seeded by {@link #capture}.
     *
     * <p>Must be called on the global tick thread (after {@code coordinator.tick()}, before
     * the next {@link #beginTick()}).
     *
     * @param blockX     world block X coordinate
     * @param blockY     world block Y coordinate
     * @param blockZ     world block Z coordinate
     * @param blockStateId opaque block-state palette ID (same space as {@link #blockStateId})
     */
    public void applyBlockWrite(int blockX, int blockY, int blockZ, int blockStateId) {
        int cx  = SectionPos.blockToSectionCoord(blockX);
        int cz  = SectionPos.blockToSectionCoord(blockZ);
        int sy  = SectionPos.blockToSectionCoord(blockY);
        long key = SectionPos.asLong(cx, sy, cz);

        LevelChunkSection section = sections.get(key);
        if (section == null) {
            // Section not yet owned — create a fresh all-air section.
            Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
            PalettedContainer<BlockState> container =
                    new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
            section = new LevelChunkSection(container, null);
            sections.put(key, section);
        }

        BlockState state = Block.stateById(blockStateId);
        section.setBlockState(blockX & 15, blockY & 15, blockZ & 15, state, false);
    }

    /**
     * Snapshot block sections and WORLD_SURFACE heights for the given chunk positions.
     *
     * <p>Heights are read via {@link Level#getHeight} (not {@code ChunkAccess.getHeight})
     * so that {@link #getHeight} returns the same value as a direct {@code Level.getHeight}
     * call at the moment of capture.
     *
     * @param level     the level to read from; must be called on the global tick thread
     * @param chunkKeys encoded chunk positions ({@link ChunkPos#pack(int, int)})
     */
    public void capture(Level level, Set<Long> chunkKeys) {
        for (long chunkKey : chunkKeys) {
            int cx = ChunkPos.getX(chunkKey);
            int cz = ChunkPos.getZ(chunkKey);
            // getChunkNow, not getChunk: a FULL-ticketed chunk whose future is still pending makes
            // getChunk pump the main-thread queue (ticket updates, entity loads) — a snapshot read
            // must never advance world loading. Not ready = no owned entity can be in it; skip.
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) continue;
            capturedChunks.add(chunkKey);

            // Snapshot WORLD_SURFACE heightmap using Level.getHeight() for semantic parity.
            int[] h = new int[256];
            int baseX = cx << 4;
            int baseZ = cz << 4;
            for (int lx = 0; lx < 16; lx++) {
                for (int lz = 0; lz < 16; lz++) {
                    h[lx * 16 + lz] = level.getHeight(Heightmap.Types.WORLD_SURFACE,
                            baseX + lx, baseZ + lz);
                }
            }
            heightMap.put(chunkKey, h);

            // Deep-copy all non-air sections (PalettedContainer.copy() inside).
            // All-air sections are skipped; getBlockState returns AIR for those.
            LevelChunkSection[] sects = chunk.getSections();
            for (int si = 0; si < sects.length; si++) {
                LevelChunkSection s = sects[si];
                if (s != null && !s.hasOnlyAir()) {
                    int sectionY = chunk.getSectionYFromSectionIndex(si);
                    long sectionKey = SectionPos.asLong(cx, sectionY, cz);
                    adoptCapturedSection(sectionKey, s.copy());
                }
            }
        }
    }

    // ── BlockSource implementation ────────────────────────────────────────────

    /** A missing neighbour has no reliable floor (zero is also a real height). */
    boolean covers(double minX, double minZ, double maxX, double maxZ) {
        for (int x = (int) Math.floor(minX) >> 4; x <= ((int) Math.floor(maxX) >> 4); x++) {
            for (int z = (int) Math.floor(minZ) >> 4; z <= ((int) Math.floor(maxZ) >> 4); z++) {
                if (!heightMap.containsKey(ChunkPos.pack(x, z))) return false;
            }
        }
        return true;
    }

    /**
     * WORLD_SURFACE height at the given block column (§2.1 BlockSource contract).
     * Delegates to {@link #getHeight}; returns 0 for uncaptured columns.
     */
    @Override
    public int surfaceHeight(int blockX, int blockZ) {
        return getHeight(blockX, blockZ);
    }

    /**
     * Horizontal friction of the block at {@code (blockX, blockY, blockZ)}.
     * Mirrors the carved path: caller passes {@code blockY = floor(pos.y - 0.500001)}.
     * Returns the MC {@code Block.getFriction()} value from the frozen snapshot.
     */
    @Override
    public float frictionBelow(int blockX, int blockY, int blockZ) {
        return getBlockState(blockX, blockY, blockZ).getBlock().getFriction();
    }

    /**
     * Opaque block-state palette ID at the given world block position (§2.1).
     * Delegates to {@link Block#getId(BlockState)} — full state granularity.
     * Air (uncaptured section) returns 0, matching {@code Block.getId(Blocks.AIR.defaultBlockState())}.
     */
    @Override
    public int blockStateId(int blockX, int blockY, int blockZ) {
        return Block.getId(getBlockState(blockX, blockY, blockZ));
    }

    // ── Block / height queries ────────────────────────────────────────────────

    /**
     * Read the WORLD_SURFACE height at the given block column.
     *
     * <p>Returns 0 if the column's chunk was not captured (should not happen
     * when {@link #capture} is called with all entity chunk positions).
     */
    public int getHeight(int blockX, int blockZ) {
        long key = ChunkPos.pack(SectionPos.blockToSectionCoord(blockX),
                                 SectionPos.blockToSectionCoord(blockZ));
        int[] h = heightMap.get(key);
        if (h == null) return 0;
        return h[(blockX & 15) * 16 + (blockZ & 15)];
    }

    /**
     * Read the block state at the given world block position.
     *
     * <p>Returns {@code Blocks.AIR.defaultBlockState()} for positions in
     * all-air sections (not captured) — identical to what a live
     * {@code Level.getBlockState} returns for those positions.
     */
    public BlockState getBlockState(int blockX, int blockY, int blockZ) {
        int cx = SectionPos.blockToSectionCoord(blockX);
        int cz = SectionPos.blockToSectionCoord(blockZ);
        int sy = SectionPos.blockToSectionCoord(blockY);
        long key = SectionPos.asLong(cx, sy, cz);
        LevelChunkSection section = sections.get(key);
        if (section == null) return Blocks.AIR.defaultBlockState();
        return section.getBlockState(blockX & 15, blockY & 15, blockZ & 15);
    }
}
