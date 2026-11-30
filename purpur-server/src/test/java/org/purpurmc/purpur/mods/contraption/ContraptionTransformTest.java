package org.purpurmc.purpur.mods.contraption;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

@AllFeatures
public class ContraptionTransformTest {
    private static final BlockPos O = new BlockPos(10, 20, 30);

    @Test
    public void transformQuarterTurns() {
        BlockPos rel = new BlockPos(2, 3, 5);
        int[][] expY = {{2, 3, 5}, {5, 3, -2}, {-2, 3, -5}, {-5, 3, 2}};
        int[][] expX = {{2, 3, 5}, {2, -5, 3}, {2, -3, -5}, {2, 5, -3}};
        int[][] expZ = {{2, 3, 5}, {-3, 2, 5}, {-2, -3, 5}, {3, -2, 5}};
        for (int q = 0; q < 4; q++) {
            assertEquals(O.offset(expY[q][0], expY[q][1], expY[q][2]), new ContraptionTransform(O, Direction.Axis.Y, q, Direction.UP, 0).apply(rel), "Y " + q);
            assertEquals(O.offset(expX[q][0], expX[q][1], expX[q][2]), new ContraptionTransform(O, Direction.Axis.X, q, Direction.UP, 0).apply(rel), "X " + q);
            assertEquals(O.offset(expZ[q][0], expZ[q][1], expZ[q][2]), new ContraptionTransform(O, Direction.Axis.Z, q, Direction.UP, 0).apply(rel), "Z " + q);
        }
        assertEquals(new ContraptionTransform(O, Direction.Axis.Y, 1, Direction.UP, 0).apply(rel),
            new ContraptionTransform(O, Direction.Axis.Y, -3, Direction.UP, 0).apply(rel));
    }

    /** Los mismos casos que `turn_pos_rotates_then_shifts` de create-rs (`src/moving.rs`). */
    @Test
    public void transformMatchesRustTurnPos() {
        BlockPos c = new BlockPos(0, 64, 0);
        assertEquals(new BlockPos(2, 64, -1), new ContraptionTransform(c, Direction.Axis.Y, 1, Direction.EAST, 2).apply(new BlockPos(1, 0, 0)));
        assertEquals(new BlockPos(0, 64, 1), new ContraptionTransform(c, Direction.Axis.X, 1, Direction.EAST, 0).apply(new BlockPos(0, 1, 0)));
        assertEquals(new BlockPos(3, 64, 0), new ContraptionTransform(c, Direction.Axis.Y, 0, Direction.EAST, 0).apply(new BlockPos(3, 0, 0)));
    }

    @Test
    public void transformMatchesStateRotationOnStairFront() {
        BlockState stairs = BuiltInRegistries.BLOCK.getValue(Identifier.parse("minecraft:oak_stairs")).defaultBlockState()
            .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        for (int q = 1; q < 4; q++) {
            var t = new ContraptionTransform(O, Direction.Axis.Y, q, Direction.UP, 0);
            Direction f = t.apply(stairs).getValue(BlockStateProperties.HORIZONTAL_FACING);
            assertEquals(O.relative(f), t.apply(BlockPos.ZERO.north()), "frente " + q);
            assertSame(StateRotation.rotate(stairs, Direction.Axis.Y, q), t.apply(stairs));
        }
    }

    @Test
    public void transformShift() {
        assertEquals(O.offset(2, 0, 0), new ContraptionTransform(O, Direction.Axis.Y, 1, Direction.EAST, 3).apply(new BlockPos(0, 0, -1)));
        assertEquals(O.below(2), new ContraptionTransform(O, Direction.Axis.Y, 0, Direction.DOWN, 2).apply(BlockPos.ZERO));
        assertEquals(O.offset(1, 2, 3), new ContraptionTransform(O, Direction.Axis.Y, 0, null, 0).apply(new BlockPos(1, 2, 3)));
    }
}
