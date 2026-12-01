// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BellAttachType;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;

/**
 * Giro de estados de bloque sobre X, Y o Z (puerto de StructureTransform.apply de Create).
 * Un cuarto = +90 grados por la regla de la mano derecha sobre el eje positivo (X este, Y arriba, Z sur).
 * Solo usa net.minecraft.*: se copia tal cual al fork.
 */
public final class StateRotation {
    private StateRotation() {}

    // Ciclos de un cuarto de vuelta positivo por eje.
    private static final Direction[] CYCLE_X = {Direction.NORTH, Direction.UP, Direction.SOUTH, Direction.DOWN};
    private static final Direction[] CYCLE_Y = {Direction.NORTH, Direction.WEST, Direction.SOUTH, Direction.EAST};
    private static final Direction[] CYCLE_Z = {Direction.UP, Direction.WEST, Direction.DOWN, Direction.EAST};

    public static Direction rotate(Direction d, Direction.Axis axis, int quarterTurns) {
        if (d.getAxis() == axis) return d;
        Direction[] c = axis == Direction.Axis.X ? CYCLE_X : axis == Direction.Axis.Y ? CYCLE_Y : CYCLE_Z;
        for (int i = 0; i < 4; i++)
            if (c[i] == d) return c[(i + Math.floorMod(quarterTurns, 4)) % 4];
        return d;
    }

    public static BlockState rotate(BlockState state, Direction.Axis axis, int quarterTurns) {
        int q = Math.floorMod(quarterTurns, 4);
        if (q == 0) return state;
        Block block = state.getBlock();

        if (axis == Direction.Axis.Y) {
            if (block instanceof BellBlock) {
                if (state.getValue(BlockStateProperties.BELL_ATTACHMENT) == BellAttachType.DOUBLE_WALL)
                    state = state.setValue(BlockStateProperties.BELL_ATTACHMENT, BellAttachType.SINGLE_WALL);
                return state.setValue(BellBlock.FACING, rotate(state.getValue(BellBlock.FACING), axis, q));
            }
            return state.rotate(q == 1 ? Rotation.COUNTERCLOCKWISE_90 : q == 2 ? Rotation.CLOCKWISE_180 : Rotation.CLOCKWISE_90);
        }

        if (block instanceof FaceAttachedHorizontalDirectionalBlock) {
            Direction facing = state.getValue(FaceAttachedHorizontalDirectionalBlock.FACING);
            AttachFace face = state.getValue(FaceAttachedHorizontalDirectionalBlock.FACE);
            if (facing.getAxis() == axis && face == AttachFace.WALL) return state;
            // Direccion del soporte (hacia donde esta el bloque al que se pega) y orientacion del mango.
            Direction support = face == AttachFace.FLOOR ? Direction.DOWN
                    : face == AttachFace.CEILING ? Direction.UP : facing.getOpposite();
            Direction handle = face == AttachFace.WALL ? Direction.UP : facing;
            support = rotate(support, axis, q);
            handle = rotate(handle, axis, q);
            if (support.getAxis().isHorizontal())
                return state.setValue(FaceAttachedHorizontalDirectionalBlock.FACE, AttachFace.WALL)
                        .setValue(FaceAttachedHorizontalDirectionalBlock.FACING, support.getOpposite());
            return state.setValue(FaceAttachedHorizontalDirectionalBlock.FACE,
                            support == Direction.DOWN ? AttachFace.FLOOR : AttachFace.CEILING)
                    .setValue(FaceAttachedHorizontalDirectionalBlock.FACING, handle);
        }

        if (block instanceof StairBlock) {
            if (state.getValue(StairBlock.FACING).getAxis() != axis) {
                for (int i = 0; i < q; i++) {
                    Direction direction = state.getValue(StairBlock.FACING);
                    Half half = state.getValue(StairBlock.HALF);
                    if (direction.getAxisDirection() == Direction.AxisDirection.POSITIVE ^ half == Half.BOTTOM
                            ^ direction.getAxis() == Direction.Axis.Z)
                        state = state.cycle(StairBlock.HALF);
                    else
                        state = state.setValue(StairBlock.FACING, direction.getOpposite());
                }
            } else if (q == 2) {
                state = state.cycle(StairBlock.HALF);
            }
            return state;
        }

        if (state.hasProperty(BlockStateProperties.FACING)) {
            Direction d = rotate(state.getValue(BlockStateProperties.FACING), axis, q);
            if (BlockStateProperties.FACING.getPossibleValues().contains(d))
                state = state.setValue(BlockStateProperties.FACING, d);
        } else if (state.hasProperty(BlockStateProperties.AXIS)) {
            Direction.Axis a = state.getValue(BlockStateProperties.AXIS);
            state = state.setValue(BlockStateProperties.AXIS,
                    rotate(Direction.get(Direction.AxisDirection.POSITIVE, a), axis, q).getAxis());
        } else if (q == 2) {
            if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                    && state.getValue(BlockStateProperties.HORIZONTAL_FACING).getAxis() == axis)
                return state;
            state = state.rotate(Rotation.CLOCKWISE_180);
            if (state.hasProperty(BlockStateProperties.SLAB_TYPE)
                    && state.getValue(BlockStateProperties.SLAB_TYPE) != SlabType.DOUBLE)
                state = state.setValue(BlockStateProperties.SLAB_TYPE,
                        state.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.BOTTOM ? SlabType.TOP : SlabType.BOTTOM);
        }
        return state;
    }
}
