package io.github.mainulf.lattice;

import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Hashes vanilla MC world state for the Phase-1 replay-diff oracle (§3.5).
 *
 * <p>All entities across all supplied levels are pooled, sorted by stable network
 * ID (assigned in spawn order, reset per-level-load), then hashed position and
 * velocity at full 64-bit double precision via FNV-1a.
 *
 * <p>Fields hashed per entity: {@code getId()}, {@code getX/Y/Z()},
 * {@code getDeltaMovement().x/y/z}.  Velocity is included because a movement
 * subsystem port that gets position right but corrupts residual velocity should
 * still show up as a divergence.
 *
 * <p>Stability preconditions: fixed seed, no mob spawning, no random-tick
 * sources, no players — see the Phase-1 scenario design in HANDOFF.md.
 */
public final class VanillaStateHasher {

    private static final long FNV_PRIME  = 0x00000100000001B3L;
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;

    private VanillaStateHasher() {}

    /**
     * Hash entity state across all supplied levels.
     */
    /** {@code -Dlattice.hashMobs}: also fold living entities' onGround, yaw, health and fall distance. */
    private static final boolean HASH_MOBS = System.getProperty("lattice.hashMobs") != null;

    public static long hash(Iterable<? extends ServerLevel> levels) {
        return hash(levels, null);
    }

    /**
     * As {@link #hash(Iterable)}, additionally folding block state when
     * {@code -Dlattice.hashBlocks} is set. {@code chunkKeys} supplies each level's FULL chunk
     * keys; it is passed in by the patched host because the accessor
     * ({@code ChunkMap.latticeVisibleChunkKeys}) is patch-only and invisible to {@code src/}.
     */
    public static long hash(Iterable<? extends ServerLevel> levels,
                            java.util.function.Function<ServerLevel, long[]> chunkKeys) {
        List<Entity> entities = new ArrayList<>();
        for (ServerLevel level : levels) {
            for (Entity e : level.getAllEntities()) {
                entities.add(e);
            }
        }
        entities.sort((a, b) -> Integer.compare(a.getId(), b.getId()));

        // Diagnostic mode (-Dlattice.hashVerbose=true): dump per-entity state so a
        // replayDiff mismatch can be localised to an entity/field by diffing the logs.
        // Lines deliberately do not contain "tick=" + "hash=" so the replayDiff
        // comparator ignores them.
        boolean verbose = Boolean.getBoolean("lattice.hashVerbose");

        long h = FNV_OFFSET;
        for (Entity e : entities) {
            if (verbose) {
                Vec3 dm = e.getDeltaMovement();
                System.out.printf("[LatticeV] id=%d %s pos=%s,%s,%s vel=%s,%s,%s%n",
                    e.getId(), e.getClass().getSimpleName(),
                    Long.toHexString(Double.doubleToRawLongBits(e.getX())),
                    Long.toHexString(Double.doubleToRawLongBits(e.getY())),
                    Long.toHexString(Double.doubleToRawLongBits(e.getZ())),
                    Long.toHexString(Double.doubleToRawLongBits(dm.x)),
                    Long.toHexString(Double.doubleToRawLongBits(dm.y)),
                    Long.toHexString(Double.doubleToRawLongBits(dm.z)));
                if (e instanceof net.minecraft.world.entity.item.ItemEntity ie) {
                    System.out.printf("[LatticeV] id=%d item %s x%d age=%d%n", e.getId(),
                        net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()),
                        ie.getItem().getCount(), ie.getAge());
                }
                if (HASH_MOBS && e instanceof net.minecraft.world.entity.LivingEntity le) {
                    System.out.printf("[LatticeV] id=%d mob ground=%b yRot=%s hp=%s fall=%s fire=%d frozen=%d air=%d%n",
                        e.getId(), le.onGround(), le.getYRot(), le.getHealth(), le.fallDistance,
                        le.getRemainingFireTicks(), le.getTicksFrozen(), le.getAirSupply());
                }
            }
            h = fnv(h, e.getId());
            h = fnv(h, Double.doubleToRawLongBits(e.getX()));
            h = fnv(h, Double.doubleToRawLongBits(e.getY()));
            h = fnv(h, Double.doubleToRawLongBits(e.getZ()));
            Vec3 v = e.getDeltaMovement();
            h = fnv(h, Double.doubleToRawLongBits(v.x));
            h = fnv(h, Double.doubleToRawLongBits(v.y));
            h = fnv(h, Double.doubleToRawLongBits(v.z));
            if (HASH_MOBS && e instanceof net.minecraft.world.entity.LivingEntity le) {
                h = fnv(h, le.onGround() ? 1 : 0);
                h = fnv(h, Float.floatToRawIntBits(le.getYRot()));
                h = fnv(h, Float.floatToRawIntBits(le.getHealth()));
                h = fnv(h, Double.doubleToRawLongBits(le.fallDistance));
                h = fnv(h, le.getRemainingFireTicks());
                h = fnv(h, le.getTicksFrozen());
                h = fnv(h, le.getAirSupply());
            }
        }
        if (HASH_BLOCKS && chunkKeys != null) {
            for (ServerLevel level : levels) h = hashBlocks(level, chunkKeys.apply(level), h, verbose);
        }
        return h;
    }

    /**
     * Set via {@code -Dlattice.hashBlocks} to extend the hash with every block state in every
     * FULL-loaded chunk (§2.5 sub-track D). Entity-only hashing cannot see a mechanic whose
     * whole observable effect is block state — fluid spread changes no entity — so a fluid
     * carve gated on entity hashes alone would be an inert discriminator. Opt-in so the
     * pre-existing gate matrix keeps hashing exactly what it always has.
     */
    static final boolean HASH_BLOCKS = System.getProperty("lattice.hashBlocks") != null;

    /**
     * Fold every block state of every FULL chunk into {@code h}, chunks in ascending
     * {@code ChunkPos.pack} order and blocks in section/y/z/x order — deterministic, no
     * HashMap iteration order dependence.
     */
    private static long hashBlocks(ServerLevel level, long[] chunkKeys, long h, boolean verbose) {
        // Only the scenario chunks (0,0) and (0,1): which outer-ring chunks have reached FULL by a
        // given tick depends on async worldgen timing, so hashing "every FULL chunk" makes two
        // identical runs disagree. A scenario chunk missing from chunkKeys (not FULL) is skipped.
        long[] keys = java.util.Arrays.stream(chunkKeys)
            .filter(k -> ChunkPos.getX(k) == 0 && (ChunkPos.getZ(k) == 0 || ChunkPos.getZ(k) == 1))
            .sorted().toArray();
        for (long key : keys) {
            LevelChunk chunk = level.getChunk(ChunkPos.getX(key), ChunkPos.getZ(key));
            long ch = FNV_OFFSET;
            LevelChunkSection[] sections = chunk.getSections();
            for (int si = 0; si < sections.length; si++) {
                LevelChunkSection section = sections[si];
                if (section == null || section.hasOnlyAir()) {
                    ch = fnv(ch, -1L - si); // all-air marker, distinct per section index
                    continue;
                }
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++)
                            ch = fnv(ch, Block.getId(section.getBlockState(x, y, z)));
            }
            if (HASH_LIGHT) ch = hashLight(level, ChunkPos.getX(key), ChunkPos.getZ(key), ch, verbose);
            if (verbose) {
                System.out.printf("[LatticeV] chunk=%d,%d blocks=%016x%n",
                    ChunkPos.getX(key), ChunkPos.getZ(key), ch);
            }
            h = fnv(h, key);
            h = fnv(h, ch);
        }
        return h;
    }

    /**
     * {@code -Dlattice.hashLight} (with {@code hashBlocks}): fold block + sky light of the scenario
     * chunks into the chunk hash (§2.4 oracle). Vanilla propagates light on a background executor,
     * so first wait (running main-thread tasks meanwhile) until every light task queued for the
     * chunk so far has run — the settled light field is a fixpoint, independent of update order.
     */
    static final boolean HASH_LIGHT = System.getProperty("lattice.hashLight") != null;

    private static long hashLight(ServerLevel level, int cx, int cz, long h, boolean verbose) {
        ThreadedLevelLightEngine engine = (ThreadedLevelLightEngine) level.getLightEngine();
        java.util.concurrent.CompletableFuture<?> settled = engine.waitForPendingTasks(cx, cz);
        engine.tryScheduleUpdate();
        level.getServer().managedBlock(settled::isDone);
        long lh = FNV_OFFSET;
        for (LightLayer layer : LightLayer.values()) {
            for (int sy = engine.getMinLightSection(); sy < engine.getMaxLightSection(); sy++) {
                DataLayer d = engine.getLayerListener(layer).getDataLayerData(SectionPos.of(cx, sy, cz));
                if (d == null) { lh = fnv(lh, -1L - sy); continue; }
                for (int y = 0; y < 16; y++)
                    for (int z = 0; z < 16; z++)
                        for (int x = 0; x < 16; x++)
                            lh = fnv(lh, d.get(x, y, z));
            }
        }
        if (verbose) System.out.printf("[LatticeV] chunk=%d,%d light=%016x%n", cx, cz, lh);
        return fnv(h, lh);
    }

    private static long fnv(long hash, long value) {
        hash ^= value;
        return hash * FNV_PRIME;
    }
}
