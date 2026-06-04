package io.github.mainulf.lattice;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Frozen snapshot of chunk block data for one tick.
 *
 * <p>Block sections are deep-copied via {@link LevelChunkSection#copy()},
 * which internally calls {@code PalettedContainer.copy()} — the concrete
 * §2.1 block-read source that replaces live {@code Level} access in the
 * sync path.
 *
 * <p><strong>Current scope (server-level, not region-owned):</strong> a single
 * instance lives in {@link io.github.mainulf.lattice.LatticeServer} and is
 * captured + consumed entirely within {@code syncFromMC} on the global tick
 * thread. Systems do not yet read it — they still receive pre-flattened
 * {@code FloorY}/{@code BlockFriction} scalar components. Making the snapshot
 * region-owned and exposing it via {@code View.blockState(x,y,z)} so systems
 * can read block state during {@code coordinator.tick()} is the genuine §2.1
 * cleanse and is the immediate next step.
 *
 * <p>{@link #capture} must be called on the global tick thread before
 * {@code coordinator.tick()}. After capture, all reads are safe from any
 * thread (frozen data; no locks needed).
 *
 * <p>Only non-air sections are stored; {@link #getBlockState} returns
 * {@code Blocks.AIR} for positions in uncaptured (all-air) sections, which
 * is behaviourally identical to what a live {@code Level.getBlockState} would
 * return for those positions.
 */
public final class RegionBlockSnapshot {

    /** sectionKey → frozen {@link LevelChunkSection} copy. Key = {@link SectionPos#asLong}. */
    private final Map<Long, LevelChunkSection> sections = new HashMap<>();
    /**
     * chunkKey → WORLD_SURFACE heights[256].
     * Index = {@code (localX * 16 + localZ)}; value = {@link Level#getHeight} result.
     * Key = {@link ChunkPos#pack(int, int)}.
     */
    private final Map<Long, int[]> heightMap = new HashMap<>();

    /** Discard the previous tick's snapshot. Call before {@link #capture}. */
    public void clear() {
        sections.clear();
        heightMap.clear();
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
            LevelChunk chunk = level.getChunk(cx, cz);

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
                    sections.put(sectionKey, s.copy());
                }
            }
        }
    }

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
