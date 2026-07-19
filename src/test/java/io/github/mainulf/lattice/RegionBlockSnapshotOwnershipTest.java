package io.github.mainulf.lattice;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Discriminating oracle test for §2.1 region-owned chunk storage (4b.0 method).
 *
 * <h2>What we are testing</h2>
 * <p>Today {@link RegionBlockSnapshot} re-borrows block data from the live MC {@code Level}
 * every tick: {@code clear()} discards the previous tick's data, {@code capture()} reads it
 * back fresh from MC. Block writes staged via {@link io.github.mainulf.lattice.ecs.Commit#setBlock}
 * are handed back to the host through {@link io.github.mainulf.lattice.ecs.PhaseScheduler#drainBlockWrites}
 * and applied to the real {@code Level} by {@code applyBlockWrites}; the engine's own snapshot
 * never sees that write — it will pick it up only on the NEXT tick's {@code capture()}, because
 * it reads from MC.
 *
 * <p>The target for this step: the engine <em>owns</em> the block storage. A block write
 * applied to the engine's owned storage in tick T is visible to block reads in tick T+1
 * WITHOUT re-reading from MC. Concretely: {@link RegionBlockSnapshot#applyBlockWrite} must
 * exist, must update the owned storage, and the updated value must survive the per-tick
 * clear/refresh cycle (i.e. NOT be lost on the next tick).
 *
 * <h2>Failure mode on current HEAD (why this is discriminating)</h2>
 * <p>On current HEAD {@link RegionBlockSnapshot} has no {@code applyBlockWrite} method.
 * This test therefore <em>fails to compile</em> — which is the correct 4b.0 failure: the
 * oracle fails for the right reason (the mechanism does not exist). Once the method is
 * added and the owned-storage model is wired, all assertions below must pass.
 *
 * <h2>What a passing test proves</h2>
 * <ol>
 *   <li>The snapshot owns its block storage: a write via {@code applyBlockWrite} is immediately
 *       readable through {@code blockStateId} — no MC round-trip needed.</li>
 *   <li>Owned storage survives a tick boundary: after calling {@code beginTick()} (the
 *       replacement for the old {@code clear()} that does NOT wipe owned data), a previously
 *       written block is still readable at its position.</li>
 *   <li>A fresh write in tick T+1 is reflected immediately: updating the same position again
 *       via {@code applyBlockWrite} overwrites the old value.</li>
 *   <li>Positions not written are still AIR: the owned storage default is air, matching the
 *       prior per-tick-capture contract for uncaptured positions.</li>
 * </ol>
 */
class RegionBlockSnapshotOwnershipTest {

    @BeforeAll
    static void bootstrapMc() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Real MC block-state IDs from the bootstrap registry. */
    private static int stateId(BlockState state) {
        return Block.getId(state);
    }

    /** Build a snapshot with OWNED block storage initialised from the given section data. */
    private static RegionBlockSnapshot snapshotWithSection(int cx, int sectionY, int cz,
                                                            LevelChunkSection section)
            throws Exception {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();
        // Seed the owned section directly via the sections map (existing reflection path
        // used by RegionBlockSnapshotTest — safe because we are testing the mechanism).
        Field sectionsField = RegionBlockSnapshot.class.getDeclaredField("sections");
        sectionsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var sections = (Map<Long, LevelChunkSection>) sectionsField.get(snapshot);
        long key = net.minecraft.core.SectionPos.asLong(cx, sectionY, cz);
        sections.put(key, section);
        return snapshot;
    }

    /** Build an empty section for chunk (cx=0, sy=0, cz=0) with the given state at local (lx,ly,lz). */
    private static LevelChunkSection sectionWith(int lx, int ly, int lz, BlockState state) {
        Strategy<BlockState> strategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        PalettedContainer<BlockState> container =
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), strategy);
        LevelChunkSection section = new LevelChunkSection(container, null);
        section.setBlockState(lx, ly, lz, state, false);
        return section;
    }

    // ── Oracle assertions ─────────────────────────────────────────────────────

    /**
     * Core discriminator: {@code applyBlockWrite} updates owned storage and the updated state
     * is immediately readable via {@code blockStateId}.
     *
     * <p>On current HEAD this test does not compile (method missing) — the correct 4b.0
     * failure mode. After the mechanism exists it must pass.
     */
    @Test
    void applyBlockWrite_updatesOwnedStorage_immediatelyReadable() {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();

        int grassId = stateId(Blocks.GRASS_BLOCK.defaultBlockState());
        int iceId   = stateId(Blocks.ICE.defaultBlockState());

        // Position (0, 0, 0) — in chunk (cx=0, sy=0, cz=0).
        // On an empty snapshot blockStateId returns AIR.
        assertEquals(stateId(Blocks.AIR.defaultBlockState()), snapshot.blockStateId(0, 0, 0),
                "pre-condition: empty snapshot returns AIR");

        // Apply a block write as if the Commit path handed it back to the owned storage.
        snapshot.applyBlockWrite(0, 0, 0, grassId);

        assertEquals(grassId, snapshot.blockStateId(0, 0, 0),
                "after applyBlockWrite the owned storage must return the written state ID");

        // Overwrite with a different state — no MC round-trip.
        snapshot.applyBlockWrite(0, 0, 0, iceId);
        assertEquals(iceId, snapshot.blockStateId(0, 0, 0),
                "second applyBlockWrite must overwrite the first");
    }

    /**
     * Survival across tick boundary: owned storage is NOT cleared when {@code beginTick()}
     * is called (the per-tick refresh method that replaces the old {@code clear()} + {@code capture()}).
     *
     * <p>This is the key invariant distinguishing owned storage from re-capture: the MC round-trip
     * is eliminated for blocks the engine already owns. A block written in tick T is visible in
     * tick T+1 without re-reading from MC.
     *
     * <p>On current HEAD {@code beginTick()} does not exist → compile failure (correct 4b.0
     * failure mode). After the mechanism is implemented, the written block must survive the call.
     */
    @Test
    void applyBlockWrite_survivesTickBoundary_beginTick_doesNotWipeOwnedData() {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();

        int sandstoneId = stateId(Blocks.SANDSTONE.defaultBlockState());

        // Tick T: apply a write to the owned storage.
        snapshot.applyBlockWrite(3, -61, 5, sandstoneId);
        assertEquals(sandstoneId, snapshot.blockStateId(3, -61, 5),
                "write must be visible immediately after applyBlockWrite");

        // Between-tick boundary: call beginTick() — owned data must survive.
        snapshot.beginTick();

        assertEquals(sandstoneId, snapshot.blockStateId(3, -61, 5),
                "owned block write must survive beginTick() — the engine owns the storage, " +
                "no re-capture from MC is required");
    }

    /**
     * Positions not written remain AIR after {@code beginTick()}: the owned-storage default is
     * air, matching the prior per-tick-capture contract for positions never written.
     */
    @Test
    void unwrittenPositions_remainAir_afterBeginTick() {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();

        // Write only position (0, 0, 0); position (7, 0, 7) is never touched.
        snapshot.applyBlockWrite(0, 0, 0, stateId(Blocks.DIRT.defaultBlockState()));
        snapshot.beginTick();

        assertEquals(stateId(Blocks.AIR.defaultBlockState()), snapshot.blockStateId(7, 0, 7),
                "unwritten position must return AIR after beginTick()");
    }

    /**
     * Seeds from MC capture are ALSO preserved across beginTick(): the owned storage that was
     * seeded from a prior {@code capture()} call (or injected section) persists unchanged when
     * beginTick() is called without any intervening applyBlockWrite at that position.
     *
     * <p>This proves that beginTick() does not call clear() on the internal section map.
     * The capture path is still used for initial seeding; ownership means the engine does not
     * RE-capture from MC on subsequent ticks — it reads from whatever is already owned.
     */
    @Test
    void capturedData_survivesBeginTick_withoutRecapture() throws Exception {
        BlockState oakLog = Blocks.OAK_LOG.defaultBlockState();
        LevelChunkSection section = sectionWith(4, 4, 4, oakLog);
        RegionBlockSnapshot snapshot = snapshotWithSection(0, 0, 0, section);

        int oakLogId = stateId(oakLog);
        assertEquals(oakLogId, snapshot.blockStateId(4, 4, 4),
                "pre-condition: captured section is readable");

        // Simulate tick boundary without calling clear() or capture() from MC.
        snapshot.beginTick();

        assertEquals(oakLogId, snapshot.blockStateId(4, 4, 4),
                "captured block must still be readable after beginTick() — " +
                "the engine owns this data and does not re-capture from MC");
    }

    /**
     * applyBlockWrite at a non-zero section (world y = -61, section y = -4 in MC 26.1 with
     * minY = -64) uses the correct section key, matching the same arithmetic as
     * {@link RegionBlockSnapshot#getBlockState}. Verifies that the section-key arithmetic is
     * consistent between the write and read paths.
     */
    @Test
    void applyBlockWrite_correctSectionKeyArithmetic_negativeY() {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();

        // blockY = -61; section y index = floor(-61 / 16) = -4.
        // Local y within section = -61 - (-4 * 16) = -61 + 64 = 3.
        int iceId = stateId(Blocks.ICE.defaultBlockState());
        snapshot.applyBlockWrite(0, -61, 8, iceId);

        assertEquals(iceId, snapshot.blockStateId(0, -61, 8),
                "applyBlockWrite at negative world-y must use the same section key as blockStateId");
    }

    /**
     * §2.1 step 3 discriminator: a section already owned (via {@code applyBlockWrite}) must NOT
     * be clobbered by a subsequent {@code capture()} re-read of the same section from MC.
     *
     * <p>Before step 3, {@code capture()} called {@code sections.put(...)} unconditionally —
     * a fresh MC read would silently overwrite an engine-owned write. This is exactly the bug
     * class that made session 56's first attempt regress the plain replayDiff gate: a block
     * mutated outside {@code Commit} (a raw {@code level.setBlock} call) relied on this
     * unconditional overwrite to become visible to the engine's snapshot. Session 57 closes that
     * gap at the source (the mutation now goes through {@code Commit} in every carved-mode
     * process — see {@code LatticeServer.RUNS_ECS_PIPELINE}), so this invariant is now safe to
     * enforce unconditionally here.
     */
    @Test
    void adoptCapturedSection_doesNotClobberAlreadyOwnedSection() throws Exception {
        int writtenId = stateId(Blocks.ICE.defaultBlockState());
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();
        snapshot.applyBlockWrite(4, 4, 4, writtenId);

        // Simulate a capture() re-read of the same section returning a stale (different) state.
        LevelChunkSection staleRead = sectionWith(4, 4, 4, Blocks.DIRT.defaultBlockState());
        java.lang.reflect.Method adopt = RegionBlockSnapshot.class
                .getDeclaredMethod("adoptCapturedSection", long.class, LevelChunkSection.class);
        adopt.setAccessible(true);
        long key = net.minecraft.core.SectionPos.asLong(0, 0, 0);
        adopt.invoke(snapshot, key, staleRead);

        assertEquals(writtenId, snapshot.blockStateId(4, 4, 4),
                "an already-owned section must not be overwritten by a re-captured copy");
    }

    /**
     * Companion to the clobber-guard test: a section NOT yet owned must still be adopted from
     * a {@code capture()} read — {@code adoptCapturedSection} only protects already-owned data,
     * it must not become a no-op for genuinely new sections.
     */
    @Test
    void adoptCapturedSection_stillAdoptsNotYetOwnedSection() throws Exception {
        RegionBlockSnapshot snapshot = new RegionBlockSnapshot();
        int oakLogId = stateId(Blocks.OAK_LOG.defaultBlockState());
        LevelChunkSection freshRead = sectionWith(4, 4, 4, Blocks.OAK_LOG.defaultBlockState());

        java.lang.reflect.Method adopt = RegionBlockSnapshot.class
                .getDeclaredMethod("adoptCapturedSection", long.class, LevelChunkSection.class);
        adopt.setAccessible(true);
        long key = net.minecraft.core.SectionPos.asLong(0, 0, 0);
        adopt.invoke(snapshot, key, freshRead);

        assertEquals(oakLogId, snapshot.blockStateId(4, 4, 4),
                "a not-yet-owned section must be adopted from the captured read");
    }
}
