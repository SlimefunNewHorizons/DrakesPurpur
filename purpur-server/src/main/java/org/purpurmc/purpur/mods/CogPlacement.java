// Copiado de loader-fabric por tools/sync_fork.py: los cambios van en el original.
package org.purpurmc.purpur.mods;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * Ayudas de colocación de engranajes de Create ({@code CogwheelBlockItem}: Small/Large/DiagonalCogHelper): con un
 * engranaje en la mano, mirando otro engranaje, el nuevo va donde engrana (no pegado a la cara clicada).
 */
public final class CogPlacement {
    /** Posición y cara de colocación (el eje del engranaje nuevo es el de {@code facing}). */
    public record Target(BlockPos pos, Direction facing) {}

    private CogPlacement() {}

    /** Direcciones que cumplen {@code keep}, de la más cercana a la más lejana del punto mirado. */
    private static List<Direction> ordered(BlockPos pos, Vec3 hit, Predicate<Direction> keep) {
        Vec3 c = Vec3.atCenterOf(pos);
        return Arrays.stream(Direction.values()).filter(keep)
            .sorted(Comparator.comparingDouble(d -> c.add(d.getStepX() * .5, d.getStepY() * .5, d.getStepZ() * .5).distanceTo(hit)))
            .toList();
    }

    private static Direction positive(Direction.Axis axis) {
        return Direction.fromAxisAndDirection(axis, Direction.AxisDirection.POSITIVE);
    }

    /**
     * Dónde va un engranaje {@code heldLarge} si se usa sobre el engranaje de {@code pos} ({@code targetLarge}, eje
     * {@code axis}) mirando el punto {@code hit}; null si no hay lugar.
     */
    public static Target find(Level level, BlockPos pos, boolean targetLarge, Direction.Axis axis, boolean heldLarge, Vec3 hit) {
        if (!heldLarge && !targetLarge) {
            // Chico junto a chico: al lado, en el plano del eje, mismo eje.
            for (Direction d : ordered(pos, hit, d -> d.getAxis() != axis)) {
                BlockPos p = pos.relative(d);
                if (level.getBlockState(p).canBeReplaced()) {
                    return new Target(p, positive(axis));
                }
            }
            return null;
        }
        if (heldLarge && targetLarge) {
            // Grande con grande: en diagonal (al lado y un paso por el eje), con el eje cruzado.
            Direction side = ordered(pos, hit, d -> d.getAxis() == axis).get(0);
            for (Direction d : ordered(pos, hit, d -> d.getAxis() != axis)) {
                BlockPos p = pos.relative(d).relative(side);
                if (level.getBlockState(p).canBeReplaced()) {
                    return new Target(p, positive(d.getAxis()));
                }
            }
            return null;
        }
        // Chico con grande (o al revés): en diagonal dentro del plano, mismo eje.
        Direction closest = ordered(pos, hit, d -> d.getAxis() != axis).get(0);
        for (Direction d : ordered(pos, hit, d -> d.getAxis() != axis && d.getAxis() != closest.getAxis())) {
            BlockPos p = pos.relative(d).relative(closest);
            if (level.getBlockState(p).canBeReplaced()) {
                return new Target(p, positive(axis));
            }
        }
        return null;
    }
}
