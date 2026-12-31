// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.GrowingPlantBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Qué corta la cosechadora de Create y qué deja ({@code HarvesterMovementBehaviour}), con su configuración por defecto:
 * replanta y no corta lo que está a medio crecer.
 */
final class Harvester {
    private static final TagKey<Block> NON_HARVESTABLE = TreeCutter.tag("create", "non_harvestable");

    private Harvester() {}

    /** La propiedad {@code age} del estado, o null. */
    private static IntegerProperty age(BlockState state) {
        for (Property<?> p : state.getProperties()) {
            if (p instanceof IntegerProperty i && p.getName().equals("age")) {
                return i;
            }
        }
        return null;
    }

    /** {@code isValidCrop}: un cultivo maduro (lo que tiene {@code age} al máximo, sin forma de choque o el cacao). */
    static boolean crop(Level level, BlockPos pos, BlockState state) {
        if (state.getBlock() instanceof CropBlock c) {
            return c.isMaxAge(state);
        }
        if (!state.getCollisionShape(level, pos).isEmpty() && !(state.getBlock() instanceof CocoaBlock)) {
            return false;
        }
        IntegerProperty age = age(state);
        if (age == null) {
            return false;
        }
        int v = state.getValue(age);
        if (state.getBlock() instanceof SweetBerryBushBlock && v <= 1) {
            return false;
        }
        return v != 0 && v == age.getPossibleValues().size() - 1;
    }

    /** {@code isValidOther}: caña, hojas, cacao maduro, plantas que crecen y las demás plantas sin {@code age} ni forma de choque. */
    static boolean other(Level level, BlockPos pos, BlockState state) {
        Block b = state.getBlock();
        if (b instanceof CropBlock) {
            return false;
        }
        if (b instanceof SugarCaneBlock || state.is(BlockTags.LEAVES)) {
            return true;
        }
        if (b instanceof CocoaBlock) {
            return state.getValue(CocoaBlock.AGE) == CocoaBlock.MAX_AGE;
        }
        if (!state.getCollisionShape(level, pos).isEmpty()) {
            return false;
        }
        return b instanceof GrowingPlantBlock || age(state) == null && b instanceof VegetationBlock;
    }

    /** {@code cutCrop}: lo que queda al cortar, replantado o el fluido que había (caña y kelp bajo el agua). */
    static BlockState cut(Level level, BlockPos pos, BlockState state) {
        Block b = state.getBlock();
        if (b instanceof CropBlock c) {
            return c.getStateForAge(0);
        }
        if (b == Blocks.SWEET_BERRY_BUSH) {
            return state.setValue(BlockStateProperties.AGE_3, 1);
        }
        if (!(b instanceof SugarCaneBlock || b instanceof GrowingPlantBlock)
            && (state.getCollisionShape(level, pos).isEmpty() || b instanceof CocoaBlock)) {
            IntegerProperty age = age(state);
            if (age != null) {
                return state.setValue(age, 0);
            }
        }
        return state.getFluidState().createLegacyBlock();
    }

    /** Lo que la cosechadora corta: ni aire ni {@code create:non_harvestable}, y un cultivo maduro u otra planta. */
    static boolean harvestable(Level level, BlockPos pos, BlockState state) {
        return !state.isAir() && !state.is(NON_HARVESTABLE) && (crop(level, pos, state) || other(level, pos, state));
    }
}
