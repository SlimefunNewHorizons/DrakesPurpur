// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods.contraption;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Giro y corrimiento de una estructura (puerto de {@code StructureTransform} de Create): gira alrededor del centro del
 * bloque {@code origin} con {@link StateRotation} (un cuarto = +90 grados, mano derecha) y corre {@code shift} bloques
 * en {@code dir}. Solo tipos de Minecraft: se copia tal cual al fork.
 */
public record ContraptionTransform(BlockPos origin, Direction.Axis axis, int quarterTurns, Direction dir, int shift) {
    /** Posición en el mundo de {@code rel}, relativa a {@code origin} al capturar. */
    public BlockPos apply(BlockPos rel) {
        BlockPos out = origin;
        if (Math.floorMod(quarterTurns, 4) == 0) out = origin.offset(rel);
        else {
            // El giro de un vector entero es la suma de los giros de sus tres ejes unitarios.
            Direction x = StateRotation.rotate(Direction.EAST, axis, quarterTurns);
            Direction y = StateRotation.rotate(Direction.UP, axis, quarterTurns);
            Direction z = StateRotation.rotate(Direction.SOUTH, axis, quarterTurns);
            out = origin.offset(
                rel.getX() * x.getStepX() + rel.getY() * y.getStepX() + rel.getZ() * z.getStepX(),
                rel.getX() * x.getStepY() + rel.getY() * y.getStepY() + rel.getZ() * z.getStepY(),
                rel.getX() * x.getStepZ() + rel.getY() * y.getStepZ() + rel.getZ() * z.getStepZ());
        }
        return dir == null || shift == 0 ? out : out.relative(dir, shift);
    }

    public BlockState apply(BlockState state) {
        return StateRotation.rotate(state, axis, quarterTurns);
    }
}
