package io.github.mainulf.lattice;

import io.github.mainulf.lattice.ecs.FluidProps;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Builds the frozen {@link FluidProps} table for the §2.5 water carve from vanilla's own
 * registries and predicates. MC-dependent half of {@link FluidProps} (which stays MC-free so
 * {@code FluidTickResolver} unit-tests without a bootstrap).
 *
 * <p>A state is <em>modelled</em> only if the resolver can decide everything vanilla's water
 * tick asks of it from this table alone:
 * <ul>
 *   <li>air (any {@code isAir()} state);</li>
 *   <li>any {@code Blocks.WATER} state;</li>
 *   <li>an <em>inert full block</em>: collision shape {@code == Shapes.block()} by identity, no
 *       dynamic shape, no fluid, not a {@link LiquidBlockContainer}, and no class between it and
 *       {@link Block} overrides {@code neighborChanged}, {@code updateShape},
 *       {@code getCollisionShape} or {@code getShape} — so a water write next to it cannot change
 *       it, and its shape cannot depend on position.</li>
 * </ul>
 * Everything else (lava, waterlogged blocks, plants, grass, …) makes the resolver hand the whole
 * component back to vanilla. Exactness never depends on this list being tight: the host also
 * validates every modelled tick's read set against the live level before committing.
 */
final class LatticeFluidProps {

    private static final Set<String> SHAPE_OR_UPDATE_HOOKS =
        Set.of("neighborChanged", "updateShape", "getCollisionShape", "getShape");

    private LatticeFluidProps() {}

    static FluidProps build(Predicate<BlockState> canHoldAnyFluid, int tickDelay, int dropOff,
                            int slopeFindDistance) {
        if (SharedConstants.DEBUG_DISABLE_LIQUID_SPREADING || SharedConstants.DEBUG_ONLY_GENERATE_HALF_THE_WORLD) {
            throw new IllegalStateException("[Lattice] water carve does not model the debug liquid flags");
        }
        int n = Block.BLOCK_STATE_REGISTRY.size();
        int[] fluidCode = new int[n];
        boolean[] modelled = new boolean[n];
        boolean[] canHold = new boolean[n];
        boolean[] fullShape = new boolean[n];
        boolean[] solid = new boolean[n];
        boolean[] air = new boolean[n];

        for (int id = 0; id < n; id++) {
            BlockState state = Block.stateById(id);
            if (state == null) continue;
            canHold[id] = canHoldAnyFluid.test(state);
            solid[id] = state.isSolid();
            air[id] = state.isAir();
            FluidState fs = state.getFluidState();
            VoxelShape shape = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            fullShape[id] = shape == Shapes.block();

            if (fs.is(Fluids.WATER) && fs.isSource()) {
                fluidCode[id] = FluidProps.SOURCE;
            } else if (fs.is(Fluids.FLOWING_WATER)) {
                fluidCode[id] = FluidProps.flowing(fs.getAmount(), fs.getValue(FlowingFluid.FALLING));
            } else {
                fluidCode[id] = FluidProps.EMPTY;
            }

            if (state.isAir()) {
                modelled[id] = fs.isEmpty() && shape == Shapes.empty();
            } else if (state.is(Blocks.WATER)) {
                modelled[id] = fluidCode[id] != FluidProps.EMPTY && shape == Shapes.empty();
            } else {
                Block block = state.getBlock();
                modelled[id] = fullShape[id]
                    && fs.isEmpty()
                    && !block.hasDynamicShape()
                    && !(block instanceof LiquidBlockContainer)
                    && !overridesShapeOrUpdateHook(block.getClass());
            }
        }

        FlowingFluid water = (FlowingFluid) Fluids.WATER;
        int[] legacy = new int[FluidProps.CODE_SPACE];
        java.util.Arrays.fill(legacy, -1);
        legacy[FluidProps.EMPTY] = Block.getId(Blocks.AIR.defaultBlockState());
        legacy[FluidProps.SOURCE] = Block.getId(water.getSource(false).createLegacyBlock());
        for (int a = 1; a <= 8; a++) {
            for (boolean falling : new boolean[] {false, true}) {
                legacy[FluidProps.flowing(a, falling)] =
                    Block.getId(water.getFlowing(a, falling).createLegacyBlock());
            }
        }

        return new FluidProps(fluidCode, modelled, canHold, fullShape, solid, air, legacy,
            BuiltInRegistries.FLUID.getId(Fluids.WATER), BuiltInRegistries.FLUID.getId(Fluids.FLOWING_WATER),
            tickDelay, dropOff, slopeFindDistance);
    }

    private static boolean overridesShapeOrUpdateHook(Class<?> c) {
        for (; c != null && c != Block.class && c != BlockBehaviour.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (SHAPE_OR_UPDATE_HOOKS.contains(m.getName())) return true;
            }
        }
        return false;
    }
}
