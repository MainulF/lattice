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
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Frozen snapshot of chunk block data for one tick (§2.1 genuine Layer-2 cleanse).
 *
 * <p>Block sections are deep-copied via {@link LevelChunkSection#copy()},
 * which internally calls {@code PalettedContainer.copy()} — the first real
 * Layer-2 block data owned by the engine.
 *
 * <p>A single instance lives in {@link io.github.mainulf.lattice.LatticeServer} and is
 * wired as a {@link io.github.mainulf.lattice.ecs.BlockSource} on every
 * {@link io.github.mainulf.lattice.ecs.PhaseScheduler} at construction time. Systems read
 * block data via {@link io.github.mainulf.lattice.ecs.View#blocks()} during
 * {@code coordinator.tick()} — no pre-flattening into ECS components, no live
 * {@code Level} access inside the tick loop.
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
public final class RegionBlockSnapshot implements BlockSource {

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

    // ── BlockSource implementation ────────────────────────────────────────────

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
